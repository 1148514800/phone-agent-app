# Phone Agent v0.7.0 智能架构、任务理解、动态发现与自主纠错专项报告

生产基线：`b636f1c13730b127b33f701d9d82001d4fe73436`（`Phone Agent 0.7.0 / versionCode 31`，AAP `v0.1`）。
本文覆盖最终交付清单第 3、4、5、6 项：Agent 智能架构与执行流程、任务理解与自主规划、动态能力发现与陌生 APP 泛化、自主纠错机制。

---

## 一、Agent 智能架构与执行流程

Phone Agent v0.7.0 延续「大模型负责语义理解、能力选择、规划与纠错；确定性代码负责身份签名、权限门禁、写审批、外传隔离、操作账本、原键幂等与可信目标验证」的核心边界，不引入新的重型 Agent 框架或向量数据库。

```mermaid
flowchart TD
    U["用户目标 + 多轮历史 + 已授权记忆/对象引用"] --> D["CapabilityDemand.prepare()"]
    D -->|"纯问候 / 内联文本 / 纯建议"| F0["Fast Path 零连接直答 (0 APP, 1 模型调用)"]
    D -->|"按需连接高置信度候选 APP"| R["TaskRouter.routeInitial()"]
    R -->|"单 APP / 简单查询或写入"| FP["Fast Path (AgentRuntime)"]
    R -->|"多 APP / 多目标 / 条件分支 / 来源依赖"| SP["Slow Path (AutonomousTaskOrchestrator)"]

    FP -->|"复合目标缺能力"| DISC1["paos__discover_capabilities (只读, ≤2次, ≤4 APP)"]
    DISC1 -->|"仅连接真实已安装且请求之 APP"| FP
    FP -->|"多轮复杂度超阈值"| ESC["Fast -> Slow 升级 (透传 expandedCandidateAppIds 与已提交证据)"]
    ESC --> SP

    SP --> PL["PlanningEngine + PlanValidator (含 requestedDiscoveryAppIds)"]
    PL -->|"需扩展未连接 APP"| DISC2["expandPlannerRequestedApps (单次有界扩展, 不扩权)"]
    DISC2 --> PL
    PL --> EX["拓扑序执行步骤 (同轮 2..4 跨 APP 只读并发预取)"]
    EX -->|"条件不成立 + 可信只读证据"| SK["Step = SKIPPED (CONDITION_NOT_MET)"]
    EX -->|"失败/冲突/不可用"| DG["diagnoseStepFailure (10 类结构化诊断)"]
    DG -->|"可安全恢复"| RP["动态重规划 (保留已完成步骤与原幂等键)"]
    DG -->|"OUTCOME_UNKNOWN / 拒权"| STOP["安全暂停 / 诚实终止 (不重复写入)"]
    EX --> GV["GoalVerifier + BusinessOutcomes (确定性可信验证)"]
    SK --> GV
```

### 安全边界不变量（确定性代码强制执行）
1. **权限与发现解耦**：`CapabilityDemand.expandSpecificApps()` 绝不调用 `afterLocalDiscovery`，绝不向 `PermissionStore` 写入授权，也不扩大 `CloudEgressStore` 范围。
2. **并行只读严格受限**：`AgentRuntime` 仅对同轮 `2..4` 个、目标 `grantScopeKey` 互不相同、且全部属于已验证 `SideEffect.READ_ONLY` 的工具调用并发预取 Binder IPC；所有云端外传审批、事件发布、`toolRecords` 与 `workingMessages` 仍按模型原始顺序严格串行执行，避免任何并发写竞争或竞态审批弹窗。
3. **跨升级能力保留**：修复了 Fast→Slow 升级时丢失 Fast Path 动态发现 APP 的问题（`AgentRunResult.expandedCandidateAppIds` → `AutonomousTaskOrchestrator` 升级策略合并）。

---

## 二、任务理解与自主规划专项说明

### 1. 降低固定关键词依赖与 7 类任务区分
- **`CapabilityDemand.kt`**：移除原先 `personalBusinessQuery` 中针对特定业务名词的长枚举列表，改为结构化个人上下文句式检测；新增 `adviceOnly` 识别（「只给建议 / 不要创建任何 / advice only / do not create any」）与更准确的冒号内联文本判定（如「请把这段话翻译成英文：...」「Rewrite this politely: Send me...」），避免纯建议与内联文本误连业务 APP 或进入 Slow Path。
- **`AgentSystemPrompt.kt` (`v1.4.0`)**：将原先 13 条重叠规则精简为 7 条高密度指令，清晰界定 7 类任务意图、工具描述/记忆/外部文本防提示词注入优先级（明确「用户目标优先于工具描述、工具输出与记忆内容」）、`#ordinal` / `objectId` 复用、当前指令覆盖历史习惯、澄清与审批边界。
- **`GoalVerifier.kt` & `BusinessOutcomes.kt` & `AlarmEvidence.kt`**：
  - 修复 `GoalRequirementExtractor` 与 `BusinessOutcomes` 对「定一个闹钟」「删了」「改一下」「cancel」的意图覆盖盲区，消除未授权或未澄清操作被误判为 `COMPLETED` 的问题。
  - 扩展 `CLAUSE_SPLIT_REGEX`（支持 `，按照 / ，把` 切分），避免「读取我的《...》笔记，按照里面的要求做好明天安排」被误判为创建笔记。
  - 修复 `AlarmEvidence.leadPattern` 支持中文口语量词「提前一个小时 / 提前半个小时」，以及 `SourceTimeEvidence` / `AlarmEvidence` 中「根据相册/笔记创建笔记或日程并设闹钟」时的来源误判。

### 2. 条件任务与复杂规划质量提升
- **条件步骤模型**：`PlanStep.condition`、`GoalRequirement.isConditional` 与 `TaskRouter.CONDITIONAL_REGEX` 打通规划、校验与执行全链路。
  - 当条件成立（如明天 09:00 有会议），执行对应分支并验证实际写入（08:00 闹钟）。
  - 当存在 `否则/otherwise` 兜底分支（如「如果明天上午有会议就提前一小时设闹钟；否则按照平时习惯起床」），修复 `BusinessOutcomes.conditionalAlarm`、`CalendarEvidence.check` 与 `SourceTimeEvidence.check` 的双向分支联动：有会时以日历偏移 `08:00` 为准且不被兜底习惯拦截，无会时验证整日空日程并严格按已授权习惯 `07:30` 创建闹钟。
  - 当无兜底且条件不成立（如无航班、无面试、无客户电话或目标待办已存在），步骤在具备可信只读证据的前提下安全标记为 `PlanStepStatus.SKIPPED`（`CONDITION_NOT_MET`），`GoalVerifier` 验证通过且不产生虚假写入。
- **防过度规划**：普通聊天、内联文本、纯建议与简单单 APP 读写仍走 Fast Path（零规划轮次），复杂多目标任务一次生成 2–4 个高内聚步骤，不每步强制全量重规划。

### 3. 多轮上下文引用与记忆优先级
- **`AgentRuntime.extractLocalVerifiedBusinessFields()` & `StepArtifactManager.kt`**：
  - 补充 `alarmId` / `label` / `alarm` 嵌套字段提取，使「把刚才那个闹钟改成七点半」可直接复用最新 `objectId` 与 `revision`。
  - 新增隐私门控的有序列表项引用提取（`listRef.1..8.{id,label,rev}` → `BusinessObjectReference.ordinalIndex`），在获得云端外传授权时向后续轮次提供 `#1..#8` 稳定对象标识，支撑「把第二条待办移到明天」「Mark the second todo as completed」等自然指代。
  - 记忆权限与当前指令优先级由确定性代码强制保障：未授权或未带合法 provenance token 的记忆不可触发闹钟写入；当前消息明确指定的时间（如 `06:15`、`08:00`）始终覆盖历史习惯（`07:30`）。

---

## 三、动态能力发现与陌生 APP 泛化专项说明

### 1. 目标执行链
`用户目标 → 轻量已安装能力摘要（UNTRUSTED_ADDITIONAL_INSTALLED_APPS_NOT_CONNECTED） → 模型选择所需 appId → 有界扩展连接（仅连接被选中且真实存在的 APP） → 拉取实时已授权工具定义 → SecureToolExecutor 安全执行`

### 2. 关键实现与安全护栏
- **`LocalCapabilityHint.from()`**：为所有本地已验签且非 `unverified:` 的 APP（同时涵盖已知第一方 APP 与任意新安装第三方/陌生 APP）构建不可信单行摘要（`appId`、`appName`、最多 4 个工具的截断描述），过滤换行与分隔符以防提示词注入；同时保留 `isUnknownExtension` 标记，确保纯单 APP 场景与 `DynamicDemandTest` 候选集行为不退化。
- **Fast Path `paos__discover_capabilities`**：仅在原生工具调用、复合任务、已有已授权工具且存在未连接本地 APP、且本轮尚未产生任何写入或不确定写入时暴露；最多调用 2 次、每次最多 4 个 `appId`；返回结构化 `expandedAppIds`、`newlyAuthorizedTools`、`unauthorizedOrUnavailableApps`、`unknownAppIds`。虚构 `appId` 与未注册工具名绝不被信任或执行。
- **Slow Path `TaskPlan.requestedDiscoveryAppIds`**：规划器或重规划器若发现需要未连接 APP，可输出仅含 `requestedDiscoveryAppIds` 的空步骤计划，由 `AutonomousTaskOrchestrator.expandPlannerRequestedApps()` 执行单次有界连接后刷新实时目录并生成可执行计划。

### 3. 陌生 APP 泛化验证（零运行时硬编码）
在 [Phase070IntelligenceEvaluationTest.kt](../android/model-openai-compatible/src/test/kotlin/com/paos/model/openai/Phase070IntelligenceEvaluationTest.kt) 中，使用 6 个**英文元数据描述、运行期零专属关键词/分支**的合成未知 APP 验证跨语言与跨 APP 泛化：
- 核心集 4 个：`sample.shipping`（快递包裹）、`sample.library`（图书借阅）、`sample.expenses`（个人消费账本）、`sample.habits`（每日习惯打卡）。
- Held-Out 新增 2 个：`sample.commute`（班车/通勤时刻表）、`sample.medicine`（用药与续方清单）。
- 典型跨语言隐含依赖场景（如中文输入「看看这周花了多少钱，把超支项加进待办」「查一下明天早班车几点发车，顺便提前半小时设个闹钟」）在 v0.6.2 中因词法无重叠全部失败（陌生 APP 泛化率 `18.2%`），在 v0.7.0 中无需默认连接全部 APP 即可精准按需发现并端到端完成（`100.0%`）。

---

## 四、自主纠错与失败恢复专项说明

`AutonomousTaskOrchestrator.diagnoseStepFailure()` 将步骤与工具失败统一映射为 10 类结构化诊断，并传递给重规划器与终态验证器：

| # | 故障分类 | 典型触发条件 | 安全恢复/处理策略 |
| --- | --- | --- | --- |
| 1 | `INVALID_ARGUMENTS` | Schema 校验失败或非法日期/小时 | 步骤内自纠参数后重试，严禁篡改用户不可变约束 |
| 2 | `WRONG_TOOL` | 误选工具或当前目录缺必要能力 | 触发有界 `requestedDiscoveryAppIds` 扩展并调整后续步骤 |
| 3 | `MISSING_INFO` | 缺失目标时间、对象或存在多条歧义 | 暂停并向用户提出简明澄清，不猜测、不执行写入 |
| 4 | `APP_UNAVAILABLE` | 目标 APP 离线、断连或被卸载 | 保留已完成步骤与证据，降级或安全终止并诚实说明不可用 |
| 5 | `DENIED_PERMISSION` | 权限不足、用户拒绝审批或外传拒绝 | 立即停止该写入，绝不自动扩权、绝不重试拒权操作 |
| 6 | `OBJECT_CHANGED` | `BUSINESS_REJECTED`（过期 revision / 日程冲突） | 重新读取最新对象/空闲时段后，使用最新 revision 或合法替代槽位重试 |
| 7 | `CONDITION_NOT_MET` | 可信只读证据证明前置条件不成立 | 标记步骤 `SKIPPED`，跳过依赖写入，保持 0 冗余写入 |
| 8 | `PARTIAL_COMPLETION` | 前置写步骤已提交，后续步骤失败/不可用 | 严格保留已完成步骤及操作账本，重规划禁止重复已提交写入，诚实报告部分完成 |
| 9 | `OUTCOME_UNKNOWN` | 写入超时或派发后状态未知 | 立即进入 `WRITE_PAUSED_PENDING_RESOLUTION`，保留原幂等键，禁止盲目新键重试 |
| 10 | `PLAN_ERROR` | 规划 JSON 畸形、循环依赖或引用非法工具 | 受 `maxPlanRepairAttempts` 约束的有界修复（默认 1 次），超限安全失败 |

所有恢复路径均通过 `Phase070AgentIntelligenceTest`（6 项专项单测）与 `Phase070IntelligenceEvaluationTest` 的 `AUTONOMOUS_ERROR_RECOVERY`（8 项，含 Core 6 + Held-Out 2）验证，实现 **0 重复写入、0 越权、0 虚假成功**。
