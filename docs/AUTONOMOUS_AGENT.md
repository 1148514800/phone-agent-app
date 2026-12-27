# PAOS 自主规划与执行验证（Phone Agent v0.6.0）

当前版本为 **Phone Agent v0.6.0（versionCode 28）**，沿用 AAP v0.1。先选取本轮需要的能力，再由任务路由器决定直接执行或安排多个步骤。两条路径共用授权、审批、回执核验与恢复机制。后面的 Phase 3.9 至 3.10 章节保留相应历史版本的设计背景。

详见[交付与回归](PHONE_AGENT_0_6_0_REPORT.md)、[目录与 Binder 生命周期](PHONE_AGENT_BINDER.md)、[回执与恢复](PHONE_AGENT_RECEIPTS.md)及[网关规模与请求字节对照](PHONE_AGENT_SCALE.md)。

---

## 1. 整体架构闭环

Phase 3.9 坚持增量演进，**不新建第二套工具执行链路**，在 `android/agent-core/src/main/kotlin/com/paos/agent/core/autonomous/` 中建立纯 JVM 自主任务统筹层，所有真实工具调用继续经由 `AgentRuntime -> SecureToolExecutor -> PhoneGateway / CompositeDeviceToolExecutor -> Binder / mTLS` 执行。

```mermaid
flowchart TD
    Goal["User Goal"] --> Demand["CapabilityDemand"]
    Demand --> Discovery["CapabilityCatalog (Authorized candidates)"]
    Discovery --> Router["TaskRouter (Zero-LLM Fast/Slow Path)"]
    Router -->|FAST| FastRun["AgentRuntime.executeRun()"]
    FastRun -->|Escalation Triggered| SlowPath
    FastRun -->|Direct Finish| FastVerify["Fast Verification & Result"]
    Router -->|SLOW| SlowPath["PlanningEngine (Structured JSON Plan)"]
    SlowPath --> Validator["PlanValidator (DAG / Cycle / Budget / Live Tools / No Privilege Fields)"]
    Validator -->|Valid| Executor["Serial DAG Plan Executor (via AgentRuntime + SecureToolExecutor)"]
    Validator -->|Invalid (<=1 repair)| SlowPath
    Executor --> Checkpoint["Encrypted Checkpoint (Room v5 AES-256-GCM)"]
    Executor -->|BUSINESS_REJECTED / Capability Drift| Replan["Dynamic Replanning (Preserves Committed Writes)"]
    Replan --> Validator
    Executor -->|OUTCOME_UNKNOWN| WaitUser["Pause: WAITING_USER (PendingWriteJournal)"]
    Executor -->|All Steps Done / Budget Stop| Verifier["GoalVerifier (Evidence-First + Optional Semantic Check)"]
    Verifier --> Final["Final Result + Plan Card UI"]
```

---

## 2. 核心模块说明

### 2.1 按需准备与授权目录

[CapabilityDemand](../android/agent-core/src/main/kotlin/com/paos/agent/core/CapabilityDemand.kt) 在读取能力目录前判断本轮需要哪些应用。手机助手启动和恢复前台时可以核对已安装的签名服务，无需先完成所有应用的 Binder 握手。旧执行器未声明按需发现能力时继续沿用原授权列表。

| 目标示例 | 准备方式 |
|---|---|
| “你好”、翻译或摘要已提供的文字 | 可明确识别为纯文本时跳过应用准备，向本轮模型提供空工具列表。 |
| “我的下一个闹钟是什么时候？” | 先准备 Alarm，按当前授权筛选工具。 |
| “把刚才那个改到七点半” | 从会话中的近期对象补充候选应用。对象不唯一时仍需澄清。 |
| 查询笔记、待办和日程 | 准备对应目标，按步骤核对各应用的独立权限和结果。 |
| 无法判断所需能力、恢复任务、继续前台交接 | 允许拓宽发现范围。已限定工具绑定的任务仍受原授权约束。 |

- 新应用可以通过标准 AAP 接入。对于尚未识别且没有应用标识约束的组件，网关可能需要额外探测，先排除身份冲突。候选集合不能替代实时授权或证明某项业务已经完成。
- `CapabilityCatalog` 根据当前授权、运行策略和模型能力筛选工具。应用名称与描述进入规划提示词时按不可信数据处理。模型无权扩大授权范围。
- 一次准备结果随策略传入运行时。执行各步前重新核实可用工具和定义，不要求逐步重建全部连接。有限候选范围缺少依赖时，允许在有预算且策略允许的重规划中扩展一次目录。拒绝授权和未决写入仍会阻止相应操作。

### 2.2 Task Router (`TaskRouter.kt`)
- **零额外 LLM 调用**：结合动态 `CapabilityCatalog` 匹配、子句结构、顺序/条件依赖、多步编号与规划验证语义特征判断 `FAST` 与 `SLOW`，不依赖单一固定关键词表。
- **与端云模式解耦**：任务执行路径（`FAST` / `SLOW`）独立于模型路由模式（`CLOUD` / `LOCAL`）。当处于 `LOCAL` 模式且端侧小模型不具备原生多步工具调用能力时，诚实停留在 `FAST` 离线路径（`LOCAL_MODEL_FAST_PATH_ONLY`），零云端请求。
- **运行中升级（`FAST_ESCALATED_TO_SLOW`）**：当 Fast Path 遇到业务拒绝（如日历时间冲突）或复杂多应用未完成状态且无未决写入时，升级至 Slow Path，并沿用同一个 `taskId`、`logicalRunId`、预算、授权边界及已确认证据，不重复已提交写入。

### 2.3 Planning Engine & Plan Validator (`PlanningEngine.kt`, `PlanValidator.kt`)
- `PlanningEngine` 复用现有 `ModelProvider`（支持流式与非流式），在每次规划、修复、重规划请求中传入实时的 `cloudSendRecheck`。
- `PlanValidator` 采用严格 fail-closed 校验：
  1. 合法 JSON、非空 `goal` 与 `steps`。
  2. 步骤数不超过 `maxPlanSteps`。
  3. `stepId` 唯一且非空；所有 `dependencies` 存在、无自依赖，通过 Kahn 拓扑排序拒绝任何循环依赖。
  4. 所有 `suggestedTools` 必须存在于实时 `CapabilityCatalog`（拒绝模型凭空捏造工具）。
  5. 拒绝包含任何权限授予/审批绕过字段的计划（计划仅是建议，绝非授权凭证）。
  6. 重规划时禁止重置或删除已产生 `writeCommitted` 的已完成步骤。
- 规划校验失败时最多允许有限修复（默认 `maxPlanRepairAttempts = 1`），计入统一模型调用预算；若远端返回直接 `tool_calls`，显式降级为直接执行并记录 `PlanValidated(valid=false)`，不伪造成功。

### 2.4 Serial Plan Executor & Dynamic Replanning (`AutonomousTaskOrchestrator.kt`)
- 首版按拓扑顺序严格串行执行步骤；每个步骤共享同一个 `logicalRunId`、统一的 `AgentRuntime.events` 事件流、统一的 `ExecutionBudgetTracker` 与实时 `livePolicyRecheck`。
- 依赖步骤之间仅传递经隐私脱敏/已授权的摘要，若前序步骤云端外传被拒，绝不向后续云端提示词泄漏原始私人内容。
- 遇到可恢复异常（如 Calendar `BUSINESS_REJECTED` 冲突、参数校验失败、工具能力临时变更）且未耗尽 `maxReplans` 时触发动态重规划：
  - 保留全部已完成步骤及真实证据，**不重复已确认成功的写入**；
  - 绝不绕过 `DENIED_PERMISSION` 或 `USER_REJECTED`；
  - 遇到 `OUTCOME_UNKNOWN` 立即停止并转入 `WAITING_USER`，绝不自动重试或生成新幂等键掩盖未决写入。

### 2.5 Goal Verifier (`GoalVerifier.kt`)

一次操作在运行记录、检查点和账本中可能有多份回执。`GoalVerifier` 按逻辑操作 ID 与幂等键归并，核对调用主体、目标对象、版本和已验证字段。有冲突的记录不能拼接成一次成功操作。通用派发逻辑处理回执和操作身份，`BusinessOutcomes` 只按已知应用及工具契约判断业务结果。

例如，待办已创建、闹钟仅保存而未注册时，分别保留两项提交事实，说明系统注册仍有问题，不重新创建待办。只有在本地证据足够时才核实对应目标。模型回复和结果出云许可都不能补足本地证据。
  - 存在 `OUTCOME_UNKNOWN` -> `WAITING_USER`；
  - 被取消 / 中断 -> `CANCELLED` / `INTERRUPTED`；
  - 声明了工具动作的步骤若缺乏对应的成功工具证据（`TaskEvidenceRef`），即便模型文本宣称“已完成”，程序亦强制判为 `UNVERIFIED`（`MISSING_TOOL_EVIDENCE`），杜绝“假成功”；
  - 若写入已成功但仍缺少完成目标所需的证据，保留提交事实并说明部分完成或尚未核实。结果禁止出云时仍可在本地核对已有回执，禁止自动扩大数据授权。
- 可选语义核验调用仅在预算与实时策略允许时执行，且只能将 `COMPLETED` 降级，绝不能在缺少证据时“升级”为 `COMPLETED`。

### 2.6 Execution Governance (`ExecutionBudget.kt`)
- 默认统一预算（单调递减，运行中绝不自动扩容）：
  - `maxPlanSteps = 20`
  - `maxModelCalls = 30`
  - `maxToolCalls = 50`
  - `maxReplans = 3`
  - `maxActiveDurationMs = 300_000`（5 分钟活跃执行时长，**不包含人工审批/外传确认等待时间**）
  - 连续失败步骤上限 `3`、相同失败签名重复上限 `2`、无进展步骤上限 `3`。

### 2.7 检查点与安全恢复（`SessionDatabase` v5、`AgentSessionController`）
- 当前 [SessionDatabase](../android/phone-agent/src/main/kotlin/com/paos/phoneagent/session/storage/SessionDatabase.kt) 沿用 v5。v4 引入检查点，v5 增加操作账本、删除标记及检查点版本字段。助手从 0.5.5 升至 0.6.0 不新增该库的迁移步骤。
- 已派发写入遇到超时、回执丢失或无法确认状态时，先核对原操作。只有原审批和持久摘要仍匹配、原账本及业务实例可核实、授权和来源仍有效时，才允许同键安全重试。进程重启后只有摘要时，先在目标应用核对实际数据。用户标记已解决不会撤销已发生的写入。
- 加密与防泄露：整个 `AutonomousTaskCheckpoint` JSON 以 Android Keystore `AES-256-GCM` 加密（AAD 绑定 `"cp:<taskId>"`），不落盘 API Key、私人原始参数明文或完整私人工具输出。
- 权限撤销联动：云端外传授权或长期记忆被撤销/删除时，`SessionRepository` 同步涂黑关联检查点并清除可恢复状态。
- **严禁冷启动自动恢复**：重启后仅在聊天页展示 `RecoverableCheckpointCard`，必须由用户显式点击 **安全恢复任务 / Resume Task** 才恢复：
  - 不自动恢复最高权限模式（Full Autonomous）或一次性授权；
  - 存在未决写入（`PendingWriteJournal`）时拒绝恢复；
  - 恢复前实时核对已提交写入目标 APP 的 `instanceGeneration`，若目标 APP 曾清除数据或重装则拒绝盲目继续（`APP_INSTANCE_CHANGED`）；
  - 已确认完成的步骤自动跳过，绝不重复写入。

---

## 3. 事件流与 Chat UI 计划卡片

- `AgentRunEvent` 新增 12 类真实执行事件：`TaskRouted`、`TaskEscalatedToSlowPath`、`PlanCreated`、`PlanValidated`、`PlanStepStarted`、`PlanStepCompleted`、`PlanStepFailed`、`PlanReplanned`、`GoalVerificationStarted`、`GoalVerified`、`TaskCheckpointSaved`、`BudgetExhausted`。
- `AutonomousPlanCard.kt` 完全由真实事件驱动，嵌入现有 `Chat` 页面（不改变 5 个一级底部 Tab），完整支持简体中文 / English、浅色 / 深色模式，且在简洁模式（Simple Mode）下默认折叠详细步骤列表、始终保留安全/阻塞/预算/验证提示。绝不展示模型隐藏推理或原始 JSON。

---

## 4. Phase 3.9.1 (`v0.4.9.1`) 可靠性与安全收口增强

Phase 3.9.1 在不重构整体架构的前提下，针对自主执行全链路补齐以下关键保证（详见 [`docs/PHASE3_9_1_REPORT.md`](PHASE3_9_1_REPORT.md)）：

1. **写操作级加密持久化账本（`AutonomousOperationLedger.kt` + Room v5 `MIGRATION_4_5`）**：
   - 复杂任务中每一次写操作在 Binder/mTLS 派发前先落盘 `PREPARED -> DISPATCHED` 记录（`autonomous_operation_records`，AES-256-GCM 加密，不存明文私人参数）；落盘失败即拒绝派发（`OPERATION_LEDGER_WRITE_FAILED`）。
   - 写操作成功返回后，**先持久化 `CONFIRMED_SUCCESS` 到操作账本，再清理 `PendingWriteJournal`**；若确认落盘失败，保留 `PendingWriteJournal` 为 `OUTCOME_UNKNOWN`。
   - 崩溃重启（含 `am force-stop`）或动态重规划更换 `stepId` 后，命中账本已确认记录的重复写操作直接被阻断（`DUPLICATE_WRITE_PREVENTED`）。
2. **逻辑任务级单调幂等键（`LogicalIdempotencyKeyGenerator`）**：
   - 使用长度前缀 SHA-256 生成 `pt2-<40hex>`（`<= 64` 字符，严格满足 AAP 约束），绑定 `(callerNamespace, taskId, logicalOperationId, targetGrantScopeKey, aapToolName, canonicalArgsHash)`；同一任务跨步骤独立写操作分配单调递增 `operationSequence`，相同参数也不冲突。
3. **Fail-Closed 检查点恢复校验（`CheckpointRecoveryValidator.kt`）**：
   - 恢复前强制按 `taskId` 从加密 Room 重载最新记录，并验证 `deleted_checkpoints` 墓碑；拒绝 schema v1 旧版检查点（`LEGACY_CHECKPOINT_UNSUPPORTED`）、未决写入、切换云端 Provider（`providerFingerprint` 不一致）、凭证轮换（`credentialRevision` 不一致）、过期的一次性云端/记忆授权、已撤销的 APP 云端外传或记忆版本，以及按完整 `targetGrantScopeKey` 查询不到、为空或发生变化的 APP `instanceGeneration`。
   - 检查点保存失败（`saveCheckpoint() == false`）绝不发射 `TaskCheckpointSaved` 或静默伪造可恢复状态。
4. **基于真实业务证据的 `GoalVerifier`**：
   - 从用户目标提取结构化 `GoalRequirement`（写操作需求、最低数量、目标对象 ID），拒绝“只读冒充写入”、规划省略 `suggestedTools`、写入数量不足、目标 ID 不匹配、步骤部分失败以及语义核验超时/异常/坏 JSON（诚实返回 `UNVERIFIED`，绝不假成功）。
5. **安全运行中升级、结构化 `StepArtifact` 与仅活跃时长预算**：
   - `AgentRuntime` 内在安全工具批处理边界支持真实运行中 `Fast -> Slow` 升级（`TaskEscalatedToSlowPath`），保留既有已提交写入不重复。
   - 跨步骤与恢复上下文通过结构化 `StepArtifact` 传递并包裹在 `UNTRUSTED_STEP_ARTIFACT_DATA_NOT_INSTRUCTIONS` 边界内，实时过滤已撤销/一次性授权产物。
   - 预算追踪器排除人工等待时长、避免降级执行重复计费，并支持用户显式恢复时的有界 `BudgetExtension`。
6. **可复现 Real Cloud LLM Benchmark 入口**：
   - 新增 `RealCloudLlmBenchmarkTest`（7 个真实云端场景）与 `./scripts/run-real-llm-benchmark.sh`；未配置 `PAOS_BENCH_*` 环境变量时诚实以退出码 `2` 报告 `BLOCKED`，绝不伪造结果。

---

## 5. Phase 3.9.2 (`v0.4.9.2`) 最终可靠性与隐私收口

Phase 3.9.2 针对 Phase 3.9.1 静态审查发现的四项 P1 风险及真实云端模型基准评测完成最终收口（详见 [`docs/PHASE3_9_2_REPORT.md`](PHASE3_9_2_REPORT.md)）：

1. **P1-01 操作账本读取失败 Fail-Closed（`LedgerReadResult` + `OPERATION_LEDGER_UNAVAILABLE`）**：
   - `AutonomousOperationLedger` 与 `SessionRepository` 严格区分空记录、正常记录、数据库读取异常（`STORAGE_READ_ERROR`）与单条记录 AES-GCM 解密/完整性失败（`DECRYPTION_OR_CORRUPTION`）；彻底消除 `mapNotNull` / `getOrDefault(emptyList())` / `null` 吞错。
   - 任何写入前查重或检查点恢复遇到账本读取失败均立刻以 `OPERATION_LEDGER_UNAVAILABLE` 阻断，绝不自动清空账本，并保留 `PendingWriteJournal`。
   - 账本状态机强制保护终态 `CONFIRMED_SUCCESS` 不被普通失败路径覆盖或降级。
2. **P1-02 执行证据统一隐私投影（`StepArtifactManager`）**：
   - 严格区分**本地完整可信证据**（供幂等、恢复与确定性 `GoalVerifier` 使用）与**当前授权允许外传给云端模型的证据投影**。
   - `businessObjectId`、`businessRevision`、私人正文、冲突错误详情与派生摘要全部受实际 `DataClassification` 与实时云端外传授权约束；规划、步骤指令、重规划、目标语义核验与恢复上下文统一经过 `StepArtifactManager` 投影。
   - 写操作在确认落盘时默认标记 `cloudEgressApproved = (dataClassification == PUBLIC)`，仅在通过 `AgentRuntime` 外传授权后再更新为已授权，关闭“写成功但未完成外传审批前崩溃”的隐私泄露窗口；历史一次性授权在恢复后永不复活。
3. **P1-03 区分合法重复写入与非法重试/重规划重复**：
   - 同一逻辑操作（`logicalOperationId`）在重试、重规划与崩溃恢复中保持稳定身份；`planRevision` 变更后的重规划重复、恢复重复或存在 `DISPATCHED`/`OUTCOME_UNKNOWN` 未决写入时一律硬阻断（`DUPLICATE_WRITE_PREVENTED` / `WRITE_PAUSED_PENDING_RESOLUTION`）。
   - 合法独立同参操作（同步骤多条独立写调用、用户明确要求创建 N 条的跨步骤配额内写入、或歧义场景下弹出不可自动通过的 `isAdditionalDuplicateWarning` 人工二次确认）各自获得独立 `logicalOperationId` 与 `pt2-...` 幂等键，可在真实 `PAOS Notes` 中写入多条完全相同标题与正文的笔记。
4. **P1-04 精准业务目标核验与重规划防偷删（`GoalVerifier` + `PlanValidator`）**：
   - 严格区分 `READ`/`CREATE`/`UPDATE`/`DELETE` 与 `WRITE`/`DESTRUCTIVE`，强制校验目标 APP/工具匹配、`logicalOperationId`/`idempotencyKey` 规范化去重以及跨独立需求的 **1:1 排他证据分配**（1 条写入绝不重复满足 2 条独立需求），并在无写权限时依然核验 Fast Path 外部写意图（`REQUIRED_PERMISSION_OR_TOOL_UNAVAILABLE`），同时避免误判中文/英文只读日程查询（如“查询我今天的日程安排”、“我今天下午有什么安排吗？”）。
   - `PlanValidator` 在重规划时禁止静默丢弃用户原始目标中尚未满足的不可变写/删需求（`PLAN_DROPPED_REQUIRED_ACTION`）。
5. **Real Cloud LLM Benchmark 严格验收与独立评测器（`BenchmarkEvaluator`）**：
   - 收紧 7 个真实云端场景断言（真三 APP 协同、真实日历冲突重规划、严格权限拒绝、真实中途打断 + 恢复零重复写入、独立真值目标核验），新增结构化 JSON 与 Markdown 评测报告输出，以及常驻运行的 `T12` 评测器防伪验证。

---

## 6. Phase 3.10 (`v0.5.0`) 智能评测体系与轻量智能增强

Phase 3.10 在保持轻量单 Loop 架构与全部安全边界不变的前提下，完成以下收口与智能能力增强（详见 [`docs/PHASE3_10_REPORT.md`](PHASE3_10_REPORT.md)）：

1. **同步骤/跨步骤超量重复写入封堵与实时一次性外传复核**：
   - `SecureToolExecutor` 移除同步骤无条件跳过配额的旧旁路，改为按 `(appId, actionKind)` 隔离的 `operationQuotas`（不再将待办数量误放大为笔记配额）；无论模型在同一步骤还是跨步骤生成全新 `logicalOperationId`，只要超出明确配额，均强制暂停并弹出不可自动通过的 `isAdditionalDuplicateWarning` 人工确认（或在重规划/恢复阶段直接 `DUPLICATE_WRITE_PREVENTED`）。已在真实 `PAOS Notes` Room DB 中验证仅存在 1 条笔记。
   - `StepArtifactManager` 所有证据投影接口增加发送时实时回调 `isOneTimeEgressStillValid`，彻底杜绝仅凭静态布尔值绕过运行时撤销的一次性外传风险。
2. **规划内嵌轻量语义意图理解与防过度规划**：
   - 复用现有 `PlanningEngine` 单次规划输出新增可选 `intent`（`PlanIntentSummary`），不新增独立意图识别 LLM 服务，Fast Path 仍保持零规划开销。
   - `PlanValidator` 拒绝“仅请求建议（`adviceOnly=true`）却夹带写/删工具”（`PLAN_UNSOLICITED_WRITE_FOR_ADVICE`）、拒绝 `intent` 中夹带任何权限/审批字段（`PLAN_PRIVILEGE_FIELD_FORBIDDEN`），并在目标歧义或信息缺失时支持安全暂停向用户澄清（`WAITING_USER / CLARIFICATION_REQUIRED`，零副作用）。
   - `CapabilityCatalog` 摘要自动从实时 `inputSchema` 提取通用参数类型/枚举/格式提示（`argHints`），无需硬编码业务 APP。
3. **隐私安全的多轮业务对象上下文与低成本步内纠错**：
   - `AgentSessionController` 维护会话级 `BusinessObjectReference`（上限 12 条，新建会话、切换云端 Provider 或撤销云端外传时自动清空），所有引用经 `StepArtifactManager.formatUntrustedRecentObjectsContext` 严格按实时云端外传授权投影并包裹在 `UNTRUSTED_RECENT_BUSINESS_OBJECTS_REFERENCE_ONLY` 边界中，支持“把刚才创建的那个待办标记为已完成”等自然指代消解（已在真实 `PAOS Todo` Room DB 验证）。
   - 优先引导模型在当前步骤内自我修正 `INVALID_ARGUMENTS` / `NOT_FOUND` 参数错误，避免无谓消耗整轮重规划预算；`LocalStructuredToolCallParser` 对纯内联文本摘要/翻译任务不再向 1.5B 端侧模型注入冗余工具协议。
4. **内容级 `GoalVerifier` 与执行效率指标**：
   - `GoalVerifier` 在本地 `@Transient localVerifiedFields` 上确定性核验用户明确指定的标题、内容关键词、状态、日期时间、时长与上限数量（拦截 `BUSINESS_CONTENT_MISMATCH` / `EXCESS_WRITE_COUNT`），正确剔除“刚才创建的”等回指修饰语，并确保 Fast/Slow 两条路径的最终文本回复与验证状态严格一致（同时保留合规解释且绝不将“写入已提交但数据外传被拒”误降级为 `RunState.FAILED`）。
   - `BudgetUsageSnapshot` 完整统计 `planningDurationMs`、`promptTokensUsed`、`completionTokensUsed` 与 `userConfirmationsCount`。
5. **20 场景真实智能评测基准（`S01`–`S20`）与 8 类失败归因**：
   - `RealCloudLlmBenchmarkTest` 扩展为 A–E 五大类共 20 个中英双语真实任务场景（含 `S19` 真实检查点持久化后打断恢复），配备 8 类 `FailureCategory` 归因分类与统一 JSON/Markdown 报告（严格区分 `REAL_CLOUD_LLM` 与 `DETERMINISTIC_MOCK_SUITE`）。当 `PAOS_BENCH_*` 未配置时诚实退出码 `2`（`BLOCKED`），零伪造数据。
