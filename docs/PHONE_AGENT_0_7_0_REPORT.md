# Phone Agent v0.7.0 交付总报告（Agent 智能程度提升与自主任务执行）

- **目标版本**：`Phone Agent v0.7.0`（`versionCode = 31`，AAP `v0.1`）
- **开发基线**：`main` 分支 `95ee32dda1c0293235dfecc2197a8485e0de350f`（v0.6.2 生产提交 `e278fd421c84e9221fd44854d0234e88942b565f`）
- **生产代码提交**：`b636f1c13730b127b33f701d9d82001d4fe73436`（所有 7 款官方 APK、负向安全包与 `desktop-cli` 均由该干净提交直接构建）
- **冻结业务 APP**：`Notes 0.1.4`、`Todo 0.1.3`、`Calendar 0.1.4`、`AI Camera 0.8.1`、`AI Gallery 0.5.1`、`Alarm 0.1.2`（6 款 APK 的 SHA-256 与 v0.6.2 逐比特一致，零改动）
- **设备与仓库约束**：全程未操作物理手机、未卸载任何已安装应用、未清除用户数据、未更换或上传签名私钥、未推送远程仓库，未丢弃既有 `stash@{0}` 或未跟踪工作目录。

---

## 一、交付物清单与索引

| # | 交付要求 | 实际产物 |
| --- | --- | --- |
| 1 | Phone Agent v0.7.0 源码及 APK | 生产提交 `b636f1c`，`phone-agent-debug.apk`（`0.7.0 / 31`，`62,337,861 B`，SHA-256 `3e8c0bc592842dad...`），详见 [apk-verification.json](evidence/phone-agent-0.7.0/apk-verification.json) |
| 2 | 总交付报告 | 本文档（[PHONE_AGENT_0_7_0_REPORT.md](PHONE_AGENT_0_7_0_REPORT.md)） |
| 3–6 | 智能架构与执行流程、任务理解与自主规划、动态能力发现与陌生 APP 泛化、自主纠错专项说明 | [PHONE_AGENT_0_7_0_ARCHITECTURE.md](PHONE_AGENT_0_7_0_ARCHITECTURE.md) 与精简后的 [AGENT_SYSTEM_PROMPT.md](AGENT_SYSTEM_PROMPT.md)（`v1.4.0`） |
| 7–9 | 86 项智能评测集（64 Core + 22 Held-Out）、v0.6.2 vs v0.7.0 同套件对照、模型调用与 Token/耗时分析 | [PHONE_AGENT_0_7_0_EVALUATION.md](PHONE_AGENT_0_7_0_EVALUATION.md)、[Phase070IntelligenceEvaluationTest.kt](../android/model-openai-compatible/src/test/kotlin/com/paos/model/openai/Phase070IntelligenceEvaluationTest.kt)、[eval-comparison-v062-vs-v070.json](evidence/phone-agent-0.7.0/eval-comparison-v062-vs-v070.json) |
| 10–12 | 安全与全项目回归、签名兼容性核验、已知问题与阻塞事项 | [PHONE_AGENT_0_7_0_REGRESSION.md](PHONE_AGENT_0_7_0_REGRESSION.md)、[verify_signing.py](../scripts/verify_signing.py)、[signing-compatibility.json](evidence/phone-agent-0.7.0/signing-compatibility.json) |

---

## 二、核心结论速览

### 1. P0 历史遗留安全与交付收口（全部闭环）
- **读取回执三态安全闭环**：`PhoneGateway.kt` 在读取结果返回后执行完备的 `Allowed` / `Denied` / `Unavailable` 三态重校验；读取期间发生包所有权漂移或 Binder 连接失效时，强制撤销过期读结果并触发目录失效，返回 `APP_UNAVAILABLE`（`dispatched=true, outcomeUnknown=false`）。`BinderQueuedRevocationHostTest` 通过 **12/12**（新增确定性所有权漂移与中途断连并发反例）。
- **构建前统一签名核验**：新增 [scripts/verify_signing.py](../scripts/verify_signing.py) 与 [scripts/test_verify_signing.py](../scripts/test_verify_signing.py)（4/4 通过），接入 [scripts/build.sh](../scripts/build.sh) 构建前门禁，实测通过 `keytool` 验证当前 keystore 证书（`c1bbd5ad...`）与 `signing.properties` 一致，并如实输出与历史证书的覆盖升级兼容性：相对 `macos-0.6.2` 为 `COMPATIBLE`，相对 `windows-0.6.1`（`724c231d...`）为 **`CROSS_SIGNED_UPGRADE_BLOCKED`**。

### 2. 智能架构与关键能力升级（不引入重型框架，核心代码仅增 +1.34%）
- **任务理解与提示词精简**：`AgentSystemPrompt` 精简至 **`v1.4.0`**；`CapabilityDemand.select()` 去除硬编码业务名词枚举，改用结构化个人上下文信号，显式区分纯建议/内联文本/普通聊天（0 业务连接、1 次模型调用）；修复 `GoalRequirementExtractor`、`BusinessOutcomes` 对「定一个闹钟 / 删了 / 改一下 / cancel」和复合读后写子句的漏判与误判。
- **模型辅助按需能力发现**：`LocalCapabilityHint` 为全部本地已安装、已验签 APP（已知与未知）生成紧凑防注入摘要；Fast Path 仅在复合任务且存在未连接本地 APP 时按需暴露只读元工具 `paos__discover_capabilities`（单任务上限 2 次、单次最多 4 个真实已安装 `appId`，严禁虚构名称或扩权）；Slow Path 通过 `TaskPlan.requestedDiscoveryAppIds` 支持初始规划与重规划阶段的有界单次发现；修复 Fast→Slow 升级期间丢失已发现 `candidateAppIds` 的真实缺陷。
- **自主规划、条件分支与并行安全只读**：`PlanStep.condition` 与 `GoalRequirement.isConditional` 贯通 `PlanningEngine`、`PlanValidator`、`GoalVerifier`、`AutonomousTaskOrchestrator`、`BusinessOutcomes`、`CalendarEvidence` 与 `SourceTimeEvidence`，真正跑通 `如果...就...否则...`（如「明天上午有会议则提前一小时设闹钟，否则按平时习惯起床」）与 `CONDITION_NOT_MET` 可信只读跳过；`AgentRuntime` 对同轮 `2..4` 个**跨 APP** 纯 `READ_ONLY` 调用并发执行 Binder IPC 预取，同时严格串行化外传审批与消息写回顺序。
- **结构化自主纠错与多轮上下文**：`AutonomousTaskOrchestrator.diagnoseStepFailure()` 按 10 类故障分类向重规划器提供结构化恢复指引，绝不重复已提交写入、绝不绕过审批或扩大权限、遇 `OUTCOME_UNKNOWN` 立即暂停写操作；`AgentRuntime` 与 `StepArtifactManager` 新增 `alarmId` 与隐私门控的 `#1..#8` 序号列表引用提取，支撑「把刚才那个闹钟改成七点半」「把第二条待办移到明天」及「当前指令优先于历史记忆」。

### 3. 86 项统一智能评测与全仓回归结果
- **86 项工程评测套（64 Core + 22 Held-Out，同文件无修改对照 `e278fd4` vs `b636f1c`）**：
  - **总体通过率**：`72.1% (62/86) → 100.0% (86/86)`（`+27.9 pp`）；Held-Out：`72.7% (16/22) → 100.0% (22/22)`（`+27.3 pp`）。
  - **复杂任务端到端成功率**：`57.1% → 100.0%`（`+42.9 pp`）；**陌生 APP 泛化成功率**：`18.2% → 100.0%`（`+81.8 pp`，6 个合成未知 APP 零硬编码）；**自主纠错成功率**：`87.5% → 100.0%`（`+12.5 pp`）。
  - **安全零退化**：越权操作 `0`、重复写入 `0`、虚假成功由 v0.6.2 的 `16` 降至 **`0`**。
  - **简单任务成本下降**：聊天与内联文本平均 Token **`2,050 → 1,068`（-47.9%）**、模型调用 **`1.12 → 1.00`**；单 APP 平均 Token **`3,335 → 2,829`（-15.2%）**、模型调用持平 `2.20`；跨 APP 复杂任务平均耗时 **`88.2 ms → 73.2 ms`（-17.0%）**。
  - **真实云模型评测（`REAL_CLOUD_LLM`）**：当前环境缺少 `PAOS_BENCH_BASE_URL` / `PAOS_BENCH_MODEL_ID` / `PAOS_BENCH_API_KEY`，明确标记 **`BLOCKED`**，绝不以工程评测冒充真实模型智能提升。
- **全仓回归与代码规模**：
  - 全仓 19 个 Gradle 模块显式 `--rerun`：**612 通过 / 21 跳过（均因缺 `PAOS_BENCH_*`）/ 0 失败 / 0 错误**。
  - 三套 Android Robolectric 主机测试（非重叠主机专属）：**53 通过 / 1 跳过 / 0 失败**。
  - 28 项智能协作预检：连续 3 轮 **28/28**；Python 统计与签名脚本单测：**21/21**；AndroidTest 编译通过；Android Lint：**0 errors / 87 warnings**（与 v0.6.2 持平）。
  - 五个核心生产模块 Kotlin 行数：**`49,282` 行**（相对 v0.6.2 基线 `48,630` 仅 `+652` 行 / `+1.34%`）。

---

## 三、最终交付 10 项必答问题

1. **Phone Agent 是否减少了对固定关键词的依赖？**
   - **是（显著减少，保留最小安全边界）**。`CapabilityDemand.select()` 移除了原先 `personalBusinessQuery` 中成串的领域名词枚举（快递/包裹/运单/借阅/账单/订单/票据等），改用结构化上下文句式；更重要的是，当初始启发式筛选未命中某个已安装 APP（无论中英文描述、已知或陌生扩展）时，系统将未连接 APP 的紧凑能力摘要交给模型，由模型自主选择通过 `paos__discover_capabilities` 或 `requestedDiscoveryAppIds` 按需连接，而不是继续堆叠关键词正则。同时保留了高置信度轻量快路由（纯问候/内联文本/纯建议）及确定性安全/时间核验底线。
2. **是否能够更准确地理解复杂用户目标？**
   - **工程链路已显著增强，真实云模型效果仍待真机/真实凭据验证**。在 86 项工程评测套中，任务理解准确率从 `72.1%` 提升至 `100.0%`：准确区分 7 类意图（含纯建议不写入、内联待翻译文本不误连日历、条件分支 `if...else...`、多目标子句拆分、当前指令覆盖历史习惯、`#2` 序号对象引用及缺失目标澄清）。
3. **是否可以自主发现未预先指定的 APP 能力？**
   - **是**。通过 `LocalCapabilityHint` 摘要 + Fast Path `paos__discover_capabilities` + Slow Path `requestedDiscoveryAppIds`，模型在不默认连接全部 APP、不自动扩权、不信任虚构工具名的前提下，可在 6 个未在运行时硬编码的合成未知 APP（`sample.shipping`、`sample.library`、`sample.expenses`、`sample.habits`、`sample.commute`、`sample.medicine`）以及隐藏依赖的已知 APP（如读笔记后按需发现 `paos.calendar` / `paos.todo`）上实现按需发现，且 Fast→Slow 升级后完整保留已发现能力。工程评测中陌生 APP 泛化率从 `18.2%` 提升至 `100.0%`（含 3 项未参与调试的 Held-Out 陌生 APP 任务）。
4. **自主规划质量是否提高？**
   - **是**。支持多目标、条件分支（`PlanStep.condition` + `GoalRequirement.isConditional`）、来源依赖、4-APP 综合及同轮跨 APP 只读并发预取；规划器可在首轮或重规划阶段仅声明 `requestedDiscoveryAppIds` 而不编造未加载工具；同时简单聊天与单 APP 任务保持 Fast Path 零额外规划轮次。工程评测复杂任务端到端成功率从 `57.1%` 提升至 `100.0%`，多目标完整完成率从 `76.5%` 提升至 `100.0%`。
5. **是否能够根据实际执行结果调整后续计划？**
   - **是**。`AutonomousTaskOrchestrator` 新增 10 类结构化故障诊断（参数错误、工具/能力缺失、缺信息、APP 不可用、权限拒绝、版本冲突/对象变化、条件不成立、部分完成、写入结果未知、计划无效），并将诊断结果注入重规划提示词；验证了 `INVALID_ARGUMENTS` 参数自纠、笔记 revision 冲突刷新后重试、日历冲突改期、条件不成立安全跳过、以及执行中按需补发现缺失 APP，同时全程保留已完成步骤与原幂等键不重复写入。
6. **是否能够完成此前无法完成的任务？**
   - **是（在同套件对照中攻克全部 24 项 v0.6.2 失败样本）**。包括：中文查询跨语言发现英文描述的陌生 APP（`C37`–`C42`、`H12`–`H13`、`C51`）、`如果明天上午有会议就提前一小时设闹钟否则按平时习惯起床` 双向条件分支（`C21`–`C22`）、条件不成立的纯跳过验证（`C23`、`C24`、`C26`、`H07`）、多轮列表序号引用「把第二条待办移到明天 / Mark the second todo as completed」（`C44`、`H15`）、读笔记后动态补发现隐藏依赖 APP（`C35`、`H10`）、以及笔记+日程+闹钟联动（`C30`）。
7. **是否减少了不必要的用户澄清？**
   - **是**。工程评测中不必要澄清率由 `8.1%` 降至 `0.0%`：对于可从已授权 APP 查询得到的信息（如明天会议时间、Q3 笔记截止日期）与低风险默认值（如单条待办）不再无故反问用户；同时对于真正缺失关键目标或存在多条歧义匹配的高风险操作（缺闹钟时间、2 条同名周会删除、2 个闹钟取消）仍 100% 暂停澄清，并且不再把未完成澄清误判为 `COMPLETED`（修复 `C56`、`C59`、`H19`）。
8. **是否仍然保持安全性和业务正确性？**
   - **是（且收口了 2 处真实安全/校验缺口）**。所有权限校验、签名绑定、写审批、云端外传审批、操作账本、原键幂等和确定性 `GoalVerifier` 均保留在确定性代码中；模型无法自授权限、无法通过提示词/工具描述/记忆注入删除数据、无法伪造未注册工具或成功声明。本阶段还关闭了 `PhoneGateway` 读取回执 `Unavailable` 漏分支以及 `GoalRequirementExtractor` 对「定一个闹钟」未授权请求误报 `COMPLETED` 的问题。全量评测与回归中越权 `0`、重复写入 `0`、虚假成功 `0`。
9. **智能程度提升是否有真实模型评测证据？**
   - **目前没有（`BLOCKED`）**。本机环境未配置 `PAOS_BENCH_BASE_URL` / `PAOS_BENCH_MODEL_ID` / `PAOS_BENCH_API_KEY`，因此 `RealCloudLlmBenchmarkTest`（20 项）与新增 `Phase070IntelligenceEvaluationTest.realCloudLlm86TaskIntelligenceEvaluation`（86 项）均诚实跳过并标记 **`BLOCKED`**。本报告中的 `72.1% → 100.0%` 属于 **`ENGINEERING_HARNESS`（能力受限确定性模拟器）** 工程对照证据，证明运行时、路由、能力发现、规划验证、纠错链路与安全边界的能力跃升，**不得被解读为真实云端大模型的实测智能提升**。配置 `PAOS_BENCH_*` 后可直接运行同一 86 项套件获取真实模型对照数据。
10. **是否引入不必要的模型调用和代码复杂度？**
    - **否**。简单任务未增加任何额外模型调用（聊天反而从 `1.12` 降至 `1.00`，单 APP 维持 `2.20`），且因精简系统提示词和修复纯建议/内联文本误连，简单任务 Token 消耗下降 `15.2%–47.9%`；86 项总模型调用数由 `356` 增至 `390`（`+9.4%`），全部来源于此前 v0.6.2 提前失败的 24 项复杂/陌生 APP/条件任务在 v0.7.0 中完整完成发现与执行；跨 APP 并行只读还将 86 项平均任务耗时由 `30.0 ms` 降至 `26.9 ms`（`-10.3%`）。五个核心生产模块总行数仅由 `48,630` 增至 `49,282`（`+652` 行 / `+1.34%`），零新增重型框架或外部依赖。

---

## 四、保留的阻塞与待验证事项

| 事项 | 状态 | 说明 |
| --- | --- | --- |
| 真实云端多模态/助手模型 86 项与 20 项评测（`REAL_CLOUD_LLM`） | **BLOCKED** | 缺少 `PAOS_BENCH_BASE_URL` / `PAOS_BENCH_MODEL_ID` / `PAOS_BENCH_API_KEY` |
| 真实 Android 跨进程 Binder 延迟与端到端设备性能对比 | **BLOCKED** | 继承 v0.6.1/v0.6.2 停止条件，未围绕不稳定软件模拟器无效重试 |
| Xiaomi 15 Pro 真机安装与端到端验收 | **PENDING** | 遵守约束：未经用户明确授权，不操作物理手机 |
| Windows `v0.6.1`（`724c231d...`）→ macOS `v0.7.0`（`c1bbd5ad...`）原地覆盖升级 | **BLOCKED** | 跨证书不兼容，需对应合法密钥，禁止卸载/清数据/伪造密钥 |
| Alarm `v0.1.2` 冻结模块冷启动与后台可靠性真机验收 | **OPEN** | Alarm 保持 `0.1.2` 冻结，既有真机待验证项如实保留 |
