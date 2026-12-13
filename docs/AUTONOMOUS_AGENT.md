# PAOS Autonomous Planning & Intelligent Execution Agent (`v0.4.9.1`)

本文档说明 PAOS Phase 3.9（`v0.4.9`）与 Phase 3.9.1（`Phone Agent v0.4.9.1`, `versionCode = 20`）在现有 AAP v0.1、`AgentRuntime`、`SecureToolExecutor` 与安全权限体系之上构建的**自主规划、操作级持久化防重与证据核验执行闭环**。

---

## 1. 整体架构闭环

Phase 3.9 坚持增量演进，**不新建第二套工具执行链路**，在 `android/agent-core/src/main/kotlin/com/paos/agent/core/autonomous/` 中建立纯 JVM 自主任务统筹层，所有真实工具调用继续经由 `AgentRuntime -> SecureToolExecutor -> PhoneGateway / CompositeDeviceToolExecutor -> Binder / mTLS` 执行。

```mermaid
flowchart TD
    Goal["User Goal"] --> Discovery["CapabilityCatalog (Dynamic Live Discovery)"]
    Discovery --> Router["TaskRouter (Zero-LLM Fast/Slow Path)"]
    Router -->|FAST| FastRun["AgentRuntime.executeRun()"]
    FastRun -->|Escalation Triggered| SlowPath
    FastRun -->|Direct Finish| FastVerify["Fast Verification & Result"]
    Router -->|SLOW| SlowPath["PlanningEngine (Structured JSON Plan)"]
    SlowPath --> Validator["PlanValidator (DAG / Cycle / Budget / Live Tools / No Privilege Fields)"]
    Validator -->|Valid| Executor["Serial DAG Plan Executor (via AgentRuntime + SecureToolExecutor)"]
    Validator -->|Invalid (<=1 repair)| SlowPath
    Executor --> Checkpoint["Encrypted Checkpoint (Room v4 AES-256-GCM)"]
    Executor -->|BUSINESS_REJECTED / Capability Drift| Replan["Dynamic Replanning (Preserves Committed Writes)"]
    Replan --> Validator
    Executor -->|OUTCOME_UNKNOWN| WaitUser["Pause: WAITING_USER (PendingWriteJournal)"]
    Executor -->|All Steps Done / Budget Stop| Verifier["GoalVerifier (Evidence-First + Optional Semantic Check)"]
    Verifier --> Final["Final Result + Plan Card UI"]
```

---

## 2. 核心模块说明

### 2.1 Dynamic Capability Discovery (`CapabilityCatalog.kt`)
- 动态从 `secureExecutor.listAuthorizedTools()` 经 `AgentRunExecutionPolicy` 与 `ModelCapabilities` 过滤后构建实时能力目录，**不硬编码 Notes、Todo、Calendar 业务组合**。
- 新安装并授权的任意 AAP APP（如基准测试中的合成测试 APP `paos.synthetic.tracker`）无需修改 Planner/Router 代码即可自动被发现、路由、规划、执行与验证。
- 所有 APP 名称与工具描述在进入规划提示词前统一包裹在 `UNTRUSTED_CAPABILITY_METADATA_NOT_INSTRUCTIONS` 边界内，防止描述注入劫持规划行为。
- 每次步骤执行前、重规划前、恢复前均重新刷新实时能力目录与能力签名。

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
- 遵循**证据优先**原则，程序强制校验：
  - 存在 `OUTCOME_UNKNOWN` -> `WAITING_USER`；
  - 被取消 / 中断 -> `CANCELLED` / `INTERRUPTED`；
  - 声明了工具动作的步骤若缺乏对应的成功工具证据（`TaskEvidenceRef`），即便模型文本宣称“已完成”，程序亦强制判为 `UNVERIFIED`（`MISSING_TOOL_EVIDENCE`），杜绝“假成功”；
  - 若写入已成功但后续只读校验因缺权限被拒或返回数据未获云端外传授权，诚实区分写入已提交与目标未完全验证（`UNVERIFIED` + `writeCommittedButUnverified = true`）。
- 可选语义核验调用仅在预算与实时策略允许时执行，且只能将 `COMPLETED` 降级，绝不能在缺少证据时“升级”为 `COMPLETED`。

### 2.6 Execution Governance (`ExecutionBudget.kt`)
- 默认统一预算（单调递减，运行中绝不自动扩容）：
  - `maxPlanSteps = 20`
  - `maxModelCalls = 30`
  - `maxToolCalls = 50`
  - `maxReplans = 3`
  - `maxActiveDurationMs = 300_000`（5 分钟活跃执行时长，**不包含人工审批/外传确认等待时间**）
  - 连续失败步骤上限 `3`、相同失败签名重复上限 `2`、无进展步骤上限 `3`。

### 2.7 Encrypted Checkpoint & Safe Recovery (`SessionDatabase` v4 + `AgentSessionController`)
- 持久化表：`autonomous_task_checkpoints`（`SessionDatabase` `version = 4`，由 `MIGRATION_3_4` 无损升级，保留既有对话与消息）。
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
