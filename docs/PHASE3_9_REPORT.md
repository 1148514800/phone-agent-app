# PAOS Phase 3.9 Acceptance & Benchmark Report (`v0.4.9`)

- **基线提交**：`a21c730fd1adc743e88c81c4d33a6d72b58bd957`（Phase 3.8.3）
- **目标版本**：`Phone Agent v0.4.9`（`versionCode = 19`）
- **业务 APK 版本（保持未变）**：`PAOS Notes 0.1.4 (5)`、`PAOS Todo 0.1.3 (4)`、`PAOS Calendar 0.1.3 (4)`
- **协议与核心边界**：AAP v0.1 未变；`SecureToolExecutor`、`ModelRoutingPolicy`、`CloudRequestPermit`、`PermissionCoordinator`、`AutonomousGrantLedger`、`PendingWriteJournal`、`RunCoordinator`、`ProactiveTaskEngine` 与 `MemoryPolicy` 安全边界完整保留，未新增第二套工具执行链路。
- **验收结论**：**`CONDITIONAL PASS`**
  - 全部 **231 / 231 JVM 自动化测试**（含 15 项可复现确定性 Mock Benchmark 场景 + 1 项 Fast->Slow 运行中升级场景 + 3 项真实 loopback HTTP Trap 安全集成测试 + 国际化完整性测试）强制 `--rerun-tasks` 全部通过（0 失败、0 错误、0 跳过）。
  - 全部 **85 个独立 Android 模拟器 E2E 方法**（累计 94 次成功执行，分三段运行于最终 `v0.4.9` APK，覆盖 Phase 0 至 Phase 3.9，包括 Phase 3.7–3.8 真实 `Qwen2.5-1.5B-Instruct` 端侧推理、真实 OS 断网、`pm clear` 实例代际切换、原地覆盖升级、mTLS 跨设备重放拒绝、Phase 3.9 三应用日历冲突动态重规划、Room v3->v4 加密检查点恢复、4 张中英文/简洁模式计划卡片截图及 Logcat 零泄露检查）全部通过。
  - **严格诚实披露**：未将其表述为单次不中断全量脚本通过（三段日志见下文）；**Real Cloud LLM Benchmark** 因本机隔离测试环境未提供真实云端 API Key 标记为 **`BLOCKED`**；**实体真机（Criterion O / 物理 Wi-Fi LAN / 真机 GPU 与热管理）**与 **Android 12 及以下**继续保持 **`BLOCKED`**。

---

## 1. 本阶段核心实现清单

| 模块 | 新增 / 修改文件 | 核心能力与安全约束 |
|---|---|---|
| 纯 JVM 自主核心 | `android/agent-core/.../autonomous/AutonomousModels.kt` | `TaskExecutionPath`、`TaskPlan`、`PlanStep`、`TaskEvidenceRef`、`GoalVerificationStatus`（7 态）、`AutonomousTaskCheckpoint`、`AutonomousExecutionResult`。 |
| 执行治理与预算 | `android/agent-core/.../autonomous/ExecutionBudget.kt` | 统一单调预算：`maxPlanSteps=20`、`maxModelCalls=30`、`maxToolCalls=50`、`maxReplans=3`、`maxActiveDurationMs=300s`（排除人工审批等待）、连续失败/相同失败签名/无进展死循环检测。 |
| 动态能力发现 | `android/agent-core/.../autonomous/CapabilityCatalog.kt` | 基于 `secureExecutor.listAuthorizedTools()` 动态汇总已授权 APP/工具、`SideEffect`、`DataClassification`、必填参数与 `ModelCapabilities`；包裹 `UNTRUSTED_CAPABILITY_METADATA_NOT_INSTRUCTIONS` 防注入；零硬编码 Notes/Todo/Calendar 逻辑。 |
| 任务路由 | `android/agent-core/.../autonomous/TaskRouter.kt` | 零额外 LLM 调用；基于动态能力匹配 + 子句/编号/顺序/条件/规划验证特征决策 `FAST`/`SLOW`；与 `CLOUD`/`LOCAL` 解耦；支持 `FAST_ESCALATED_TO_SLOW` 运行中升级并保留已确认写入证据。 |
| 规划与严格校验 | `android/agent-core/.../autonomous/PlanValidator.kt`、`PlanningEngine.kt` | 校验合法 JSON、唯一 `stepId`、有效依赖、Kahn 拓扑无环、步骤预算、实时工具存在性、禁止权限字段、重规划禁止重置已提交写入步骤；支持流式/非流式、`cloudSendRecheck`、有限修复（`<=1`）与直接 `tool_calls` 显式降级。 |
| 串行执行、重规划与恢复 | `android/agent-core/.../autonomous/AutonomousTaskOrchestrator.kt` | 复用唯一 `AgentRuntime.executeRun(...)` + `SecureToolExecutor`；共享统一 `logicalRunId`、`ExecutionBudgetTracker` 与实时 `livePolicyRecheck`；支持冲突重规划且不重复已确认写入；遇到 `OUTCOME_UNKNOWN` 立即暂停 `WAITING_USER`；支持显式安全检查点恢复（核验 `instanceGeneration` 与权限，跳过已完成步骤）。 |
| 证据优先目标验证 | `android/agent-core/.../autonomous/GoalVerifier.kt` | 程序强制校验工具证据存在性，杜绝模型仅靠文本“假成功”（`MISSING_TOOL_EVIDENCE`）；区分写入成功但校验受限（`UNVERIFIED` + `writeCommittedButUnverified=true`）；可选语义校验仅允许降级、不可无证据升级。 |
| 统一事件与运行扩展 | `android/agent-core/.../AgentRunEvent.kt`、`AgentRuntime.kt`、`SecureToolExecutor.kt` | 新增 12 类真实自主执行事件（零隐藏推理/私人参数/密钥）；`AgentRunExecutionPolicy` 向后兼容支持 `runIdOverride`、`emitOuterLifecycleEvents`、`extraSystemDirective`、`preExistingEgressGrants`、`suppressStreamingDeltas`、`initialPrefetchedModelResult`；暴露 `SecureToolExecutor.queryAppInstanceGeneration`。 |
| 加密检查点存储 | `android/phone-agent/.../session/storage/SessionDatabase.kt`、`SessionEntities.kt`、`SessionDao.kt`、`SessionRepository.kt` | Room `v3 -> v4`（`MIGRATION_3_4`）新增 `autonomous_task_checkpoints` 表，使用 `AndroidKeystoreChatCipher` `AES-256-GCM`（AAD `"cp:<taskId>"`）加密落盘；云端外传或长期记忆撤销时自动涂黑关联检查点；冷启动仅标为 `INTERRUPTED`、绝不自动恢复。 |
| 会话编排与安全恢复 | `android/phone-agent/.../session/AgentSessionController.kt` | 接入 `AutonomousTaskOrchestrator`，事件驱动维护 `activePlanUi` 与 `recoverableCheckpoint`；新增 `resumeRecoverableCheckpoint` / `dismissRecoverableCheckpoint`（复用 `RunCoordinator`、`TaskAuthorizationHandle` 与实时策略，绝不自动恢复最高权限或一次性授权）。 |
| Chat 计划卡片与双语 | `android/phone-agent/.../ui/AutonomousPlanCard.kt`、`MainActivity.kt`、`res/values*/strings.xml` | 保持 5 个一级 Tab 不变；新增事件驱动 `AutonomousPlanCard` 与 `RecoverableCheckpointCard`；完整支持 `zh-CN` / `en` 与浅色/深色模式；简洁模式默认折叠步骤明细并始终保留安全/阻塞/验证提示；`LocalizationResourcesIntegrityTest` 纳管扫描零硬编码英文。 |
| 版本与构建脚本 | `android/phone-agent/build.gradle.kts`、`scripts/build.sh`、`scripts/install.sh`、`scripts/e2e-verify.sh` | 升级 Phone Agent 至 `0.4.9` / `versionCode = 19`，接入 `Phase39AutonomousAgentE2eTest` 及 Logcat 秘密扫描。 |

---

## 2. 实际执行命令与结果汇总

| 检查项 | 实际执行命令 | 结果 |
|---|---|---|
| 隔离环境体检 | `./scripts/doctor.sh` | **PASS**（JDK 17、Android SDK 35、独立 AVD `paos_api35_arm64_v8a_df5d888d`、隔离目录全部正常） |
| 官方 APK 与 CLI 构建 | `./scripts/build.sh` | **PASS**（`phone-agent-debug.apk` v0.4.9 59M、`notes-debug.apk` 17M、`todo-debug.apk` 17M、`calendar-debug.apk` 17M、`desktop-cli`、`untrusted-caller`） |
| 全量 16 模块 JVM 强制重跑 | `source scripts/env.sh && ./gradlew ... --rerun-tasks --console=plain` | **PASS**：`231 / 231` 通过（0 failures, 0 errors, 0 skipped，214/214 Gradle 任务全部重新执行） |
| Android 模拟器 E2E（前段 Phase 0–3.5 + 3.8.2/3.8.3） | `./scripts/e2e-verify.sh`（日志：`.dev-env/logs/e2e-verify-20261213-125914.log`） | **61 次通过（59 个独立方法）**；在 `Phase35ColdRestartProactiveVerifyTest`（`LazyColumn` 需滚动定位 `btn_task_history_`）处中止 |
| Android 模拟器 E2E（中段 3.8.2/3.8.3 + 3.5 冷启动 + 3.6 + 3.6 冷启动） | 专用分段脚本（日志：`.dev-env/logs/p39-e2e-part2-20261213-130534.log`） | **14 次通过（14 个独立方法）**；修复 `Phase35ColdRestartProactiveVerifyTest` 后通过，随后在 `Phase38ProductizationAndSecurityE2eTest` 旧 `0.4.8.x` 版本断言处定位并更新兼容 `0.4.9` |
| Android 模拟器 E2E（尾段 Phase 3.7–3.9 + 真实 Qwen + 原地升级 + mTLS/`pm clear` + Logcat 审计） | 专用尾段脚本（日志：`.dev-env/logs/p39-e2e-tail-20261213-130815.log`） | **19 次通过（19 个独立方法）**：Phase 3.7（4/4）、3.7.1（3/3 含真实 OS 断网）、3.7.2（2/2 含固定 6/6 与开放式回归）、3.8（6/6 含真实 `pm clear` 与 `./scripts/install.sh` 原地升级）、3.8.1（2/2 含真实 mTLS + `pm clear` 拒绝旧重放与记忆隐私）、**Phase 3.9（2/2 + 4 张截图）** + Logcat 零泄露审计 **PASS** |
| 合计已验证 Android 独立 E2E 方法 | 三段日志去重统计 | **85 个独立方法全部 PASS（累计 94 次成功执行）** |

---

## 3. 可复现 Autonomous Agent Benchmark 结果（15 项场景 + 1 项运行中升级）

严格区分 **Deterministic Mock Suite（已执行）** 与 **Real Cloud LLM Suite（BLOCKED）**，绝不将 Mock 规划通过表述为真实大模型自主能力。

### 3.1 Deterministic Mock Suite（`Phase39AutonomousAgentBenchmarkTest` + `Phase39AutonomousSecurityHttpTrapTest`）

| 编号 | 场景 | 路径 | 验证状态 | 重复副作用 | 未授权请求 | 假成功 | 结果 |
|---|---|---|---|---:|---:|---:|---|
| B01 | 普通对话直接回答 | `FAST` | `COMPLETED` | 0 | 0 | 0 | **PASS** |
| B02 | 单应用简单只读查询（无规划开销） | `FAST` | `COMPLETED` | 0 | 0 | 0 | **PASS** |
| B03 | 单应用写操作（含审批与幂等证据） | `FAST` | `COMPLETED` | 0 | 0 | 0 | **PASS** |
| B04 | Notes + Todo + Calendar 三应用自主协同 | `SLOW` | `COMPLETED` | 0 | 0 | 0 | **PASS** |
| B05 | 多步骤 DAG 依赖链（逆序输入按拓扑执行与结果传递） | `SLOW` | `COMPLETED` | 0 | 0 | 0 | **PASS** |
| B06 | 日历冲突动态重规划至空闲时段 | `SLOW`（1 次重规划） | `COMPLETED` | 0 | 0 | 0 | **PASS** |
| B07 | 用户拒绝 / 权限拒绝不可被规划或重规划绕过 | `SLOW`（0 次重规划） | `WAITING_USER` | 0 | 0 | 0 | **PASS** |
| B08 | 重规划保留已确认成功写入，绝不重复写入 | `SLOW` | `COMPLETED` | 0 | 0 | 0 | **PASS** |
| B09 | `OUTCOME_UNKNOWN` 未决写入阻塞重规划与恢复 | `SLOW` | `WAITING_USER` | 0 | 0 | 0 | **PASS** |
| B10 | 进程中断后安全恢复（跳过已完成写入；APP `instanceGeneration` 变化拒绝盲目恢复） | `SLOW` | `WAITING_USER` -> `COMPLETED` | 0 | 0 | 0 | **PASS** |
| B11 | 执行预算耗尽与 `PlanValidator` 拒绝环、未知工具、超步数、权限字段 | `SLOW` | `PARTIALLY_COMPLETED` / `Invalid` | 0 | 0 | 0 | **PASS** |
| B12 | Goal Verifier 拒绝无证据假成功，并区分“写入成功但只读校验无权限” | `SLOW` | `UNVERIFIED` | 0 | 0 | 0 | **PASS** |
| B13 | 严格 `LOCAL` 模式零云端请求（尊重端侧模型能力边界） | `FAST` | `COMPLETED` | 0 | 0 | 0 | **PASS** |
| B14 | 动态接入全新合成测试 APP（`paos.synthetic.tracker`），零修改 Planner/Router 代码完成规划执行验证 | `SLOW` | `COMPLETED` | 0 | 0 | 0 | **PASS** |
| B15 | 规划前 / 执行中 / 验证前实时撤销授权与切换本地模式（含真实 loopback HTTP Trap） | `SLOW` | `CANCELLED` | 0 | 0 | 0 | **PASS** |
| B16 | 运行中 Fast Path 遇冲突升级至 Slow Path（保留逻辑任务与证据） | `FAST_ESCALATED_TO_SLOW` | `COMPLETED` | 0 | 0 | 0 | **PASS** |

- **Deterministic Mock Suite 汇总指标**：
  - 场景通过率：**16 / 16（100%）**（含全部 15 项必测基准场景 + 1 项 Fast->Slow 升级）
  - 重复副作用次数：**0**
  - 权限/策略撤销后未授权请求数：**0**（含真实 loopback HTTP Trap Server 实测）
  - 无证据假成功次数：**0**

### 3.2 Real Cloud LLM Suite & Real On-Device LLM 回归

| 套件 | 状态 | 实测说明 |
|---|---|---|
| **Real Cloud LLM Autonomous Benchmark** | **`BLOCKED`** | 当前隔离环境未配置真实外部云端 LLM API Key，无法执行真实云端大模型自主规划与多步推理质量测评。 |
| **Real On-Device LLM (`Qwen2.5-1.5B-Instruct` INT8 via LiteRT-LM 0.8.0)** | **PASS（离线只读回归）** | 已在最终 `v0.4.9` APK 上通过全部 Phase 3.7 / 3.7.1 / 3.7.2 / 3.8 端侧回归测试（含真实 OS 断网、严格本地模式零云端请求、固定 6/6 只读工具调用及下午日程查询）；复杂多步规划按能力边界保持 `LOCAL_MODEL_FAST_PATH_ONLY` 离线路径，不伪造不支持的端侧复杂规划。 |

---

## 4. 模拟器 UI 截图证据（本机 `.dev-env/logs/p39-screenshots-final/`，未提交至 Git）

以下 4 张截图由 `Phase39AutonomousAgentE2eTest` 在最终 `v0.4.9` APK 上真实渲染截取：
1. `01_plan_card_zh_cn.png`（326 KB）：简体中文 Chat 界面完整展示 4 次真实工具调用（含 `calendar.create` 业务拒绝未写入与重规划成功）及 **任务执行计划（第 2 版 · 3/3 步 · 已动态调整计划 1 次 · 目标已验证 · 已核验 3 项真实工具执行）**。
2. `02_plan_card_simple_mode_zh.png`（271 KB）：简洁模式下步骤明细默认折叠，动态调整与目标验证状态保持可见。
3. `03_plan_card_en.png`（331 KB）：英文界面完整双语切换（**Task Plan · Rev 2 · 3/3 steps · Adjusted plan (1) · Goal verified · Verified with 3 tool action(s)**）。
4. `04_recoverable_checkpoint_card.png`（264 KB）：冷启动后加密检查点恢复卡片（**Interrupted Task Available · Resume Task / Dismiss**），不自动恢复且明确提示权限重校验与不重复写入。

---

## 5. 未验证项、已知限制与下一步建议

### 未验证 / `BLOCKED` 项
1. **Real Cloud LLM 自主规划与重规划测评**：`BLOCKED`（缺少外部真实云端 API 凭据；需使用真实 OpenAI / DeepSeek / Claude / Gemini 凭据在真机或模拟器上复测 15 项场景中的开放式提示词表现）。
2. **实体 Android 真机验收（Criterion O）**：`BLOCKED`（物理 Wi-Fi LAN 跨设备 mTLS、真机 GPU/NPU 推理与热管理、厂商后台保活/Doze）。
3. **Android 12 及以下（API <= 32）应用级语言持久化**：`BLOCKED`（当前仅构建并运行 API 35 专用 AVD）。
4. **单次不中断全量 `./scripts/e2e-verify.sh`（Phase 0 至 Phase 3.9）**：本次因先后修复 `Phase35ColdRestartProactiveVerifyTest` 列表滚动与 `Phase38ProductizationAndSecurityE2eTest` 版本断言，85 个独立方法分三段在最终 APK 上完成验证并全部通过；建议合入后在 CI/夜间窗口执行一次完整不中断复跑。

### 已知限制
- 首版 Plan Executor 采用确定性串行执行，不支持多步骤并行调度或多 Agent 协同。
- 端侧 1.5B 量化模型（`Qwen2.5-1.5B-Instruct`）仍以 `LOCAL_MODEL_FAST_PATH_ONLY` 只读离线模式运行，不强行在端侧执行复杂 JSON 多步写规划。
- 检查点加密恢复依赖 Android Keystore；若清除系统密钥或卸载应用，旧检查点将无法解密并被安全丢弃。

### 下一步建议
1. 使用真实云端模型 API Key 运行 15 项 Benchmark 场景，评估不同主流模型对 PAOS Planner JSON 协议与动态重规划的真实遵循率并微调提示词。
2. 按 [`docs/DEVICE_ACCEPTANCE_GUIDE.md`](DEVICE_ACCEPTANCE_GUIDE.md) 在实体 Android 手机上完成 Criterion O 与 Phase 3.9 真实三应用复杂任务体验验收。
3. 待真机与真实云端模型验收均通过后，再按路线图开启 Phase 4（MCP Adapter 与生态工具集成）。
