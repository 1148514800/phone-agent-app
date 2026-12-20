# PAOS AI Camera 0.8 — 多步骤视觉任务自主执行交付与验收报告

- **基线提交**：`71bd66bb96772e4f133dbee6a97c70510e80208b`（PAOS AI Camera 0.7）
- **目标版本**：`com.paos.camera` `v0.8.0`（`versionCode = 9`）；`com.paos.phoneagent` 沿用 `v0.5.0`（`versionCode = 22`）
- **构建环境**：隔离的 `PAOS_ENV_ROOT`（`scripts/env.sh`），第一方同签名 debug 构建，已导出至本机 `$PAOS_ENV_ROOT/releases/` 并经 `apksigner verify` 验签通过。

| 产物 | 版本与包名 | SHA-256 |
| --- | --- | --- |
| `PAOS-AI-Camera-v0.8.0.apk` | `0.8.0` (`versionCode=9`) · `com.paos.camera` · AAP `paos.camera` | `721299284b5702601836f17b559e67a6bda7f55c197aae41a0cf7f5e07f6c4b2` |
| `PAOS-Phone-Agent-camera-0.8.0.apk` | `0.5.0` (`versionCode=22`) · `com.paos.phoneagent` | `9bdae52bfd9f57a117a2d6282a82a705720bded6e3d775a611453405ccdadd5b` |

`aapt2 dump permissions` 核查确认 `com.paos.camera` 仅声明 `CAMERA`、`INTERNET`、`WRITE_EXTERNAL_STORAGE`（`maxSdkVersion=28`）及 AndroidX 内部 `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`，未新增任何后台相机、录音、定位或相册读取权限。

---

## 1. 核心实现范围

1. **通用任务暂停与续接（`WAITING_HANDOFF`）**：
   - 修复 0.7 中 `PENDING_HANDOFF`（携带 `resultTool`）被 `AgentRuntime` 返回为 `RunState.COMPLETED` 的问题；在 `AgentRuntime`、`AgentRunEvent`、`AutonomousModels`、`AutonomousTaskOrchestrator`、`GoalVerifier`、`CheckpointRecoveryValidator` 与 `AgentSessionController` 中贯通通用的 `RunState.WAITING_HANDOFF`、`PlanStepStatus.WAITING_HANDOFF` 和 `GoalVerificationStatus.WAITING_HANDOFF`。
   - 无论处于 `STANDARD`、`AUTO_APPROVE_WRITES` 还是 `FULL_AUTONOMOUS` 模式，当任务步骤命中 `PENDING_HANDOFF` 时立即暂停整个自主任务并持久化加密检查点，不将当前步骤标记为完成，也不提前执行后续步骤。
   - 用户完成采集返回后，续接直接复用原 `taskId`、原 `TaskPlan`、已完成步骤和 `AutonomousOperationLedger`，不再重新创建新任务。
2. **多步骤视觉任务自主执行与顺序多次采集**：
   - 基于既有 `TaskRouter`、`PlanningEngine`、`AutonomousTaskOrchestrator` 与 `GoalVerifier`（无硬编码工作流、无平行执行引擎），支持单次视觉采集驱动 Notes / Todo / Calendar 多步骤协作，以及单任务内顺序式多次采集（例如多页文档分页采集后综合生成一篇笔记）。
   - `CameraTasks` Room 数据库完成 `v3 -> v4` 迁移，增加 `visionVersion` 字段记录每次分析版本号并在 `camera.get_vision_result` 中随 `sourceId` 一并返回；同一任务下多页视觉任务顺序共存，已完成页在有效期内可按 `taskId` 读取。
3. **用户补充信息机制（`WAITING_CLARIFICATION`）**：
   - 在 `AgentRuntime` 与 `AutonomousTaskOrchestrator` 中将缺失或歧义字段（年份、日期、时间、时区、截止时间及提示注入确认）纳入 `PlanStepStatus.WAITING_CLARIFICATION` / `PendingClarificationRef` 检查点生命周期。
   - 区分不同业务的必要字段：具备完整 ISO `YYYY-MM-DD` 的仅日期待办（`todo.create`）不再被强制要求提供具体时间和时区（`Vision.parse` 与 `AgentRuntime` 同步对齐）；日程创建（`calendar.create`）缺少日期/年份/起止时间/时区时在派发写入前暂停。
   - 用户在原聊天框直接回复补充信息即可自动绑定至原暂停任务与原视觉来源（记录为 `UserClarificationEntry`，不将模型猜测当成用户确认），跳过已完成步骤并继续未完成步骤，无需重新拍摄或重复描述原始目标。
4. **重复执行防护与异常恢复**：
   - `AgentSessionController.resumeHandoff` 统一走检查点续接与单飞保护（`activeJob` + `RunCoordinator` + 已消费任务去重），修复重复点击“读取结果并继续”可能触发重复写入的问题。
   - 结合 `AutonomousOperationLedger`、幂等键与 `committedSourceIdsByOp`，确保进程重启恢复、局部步骤失败续接以及相机内重新分析产生新 `sourceId` / `version` 时，均不重复或静默覆盖已完成业务记录；`OUTCOME_UNKNOWN` 继续暂停并拦截恢复。
5. **安全、权限与隐私边界**：
   - `AutonomousTaskCheckpoint` 与 `StepArtifactManager` 严格不保存敏感视觉原文，仅保存任务 ID、`VisionSourceRef`（`handoffTaskId` / `sourceId` / `version` / `expiresAtMs`）、执行状态、用户确认的结构化补充信息及脱敏回执。
   - 视觉结果触发的 `hasUntrustedExternalEvidence` 粘性标记随检查点持久化并跨步骤、重规划、补充信息暂停及进程重启保留，强制后续所有业务写入携带 `requireExplicitApproval = true`（即使开启 `FULL_AUTONOMOUS` 也必须人工确认）。
   - 一次性云端外传授权（`SENSITIVE_ONE_TIME_ONLY` / `ALLOW_ONCE`）不自动延续至暂停后或重启后的后续运行；恢复时重新校验 `camera.vision` 权限、有效期、提供方指纹、凭证版本与目标 APP `instanceGeneration`。
6. **交互体验升级**：
   - 聊天页 `AutonomousPlanCard`、`RecoverableCheckpointCard` 及任务中心 `TasksTabScreen`（运行中/暂停任务分区）清晰展示任务目标、已完成步骤、当前暂停状态（等待视觉采集 / 等待补充信息）、一键打开目标应用与“读取结果并继续”操作，完整支持简体中文与英文。

---

## 2. 自动化测试与验证结果

### 2.1 JVM 与模块单元测试（17 个模块全量回归）

执行命令：
```bash
source scripts/env.sh && ./scripts/test.sh --jvm-only
```

- **结果**：**`337 / 337` 已执行测试全部通过**（`total = 357`, `executed = 337`, `passed = 337`, `failed = 0`, `skipped = 20` 项需在线模型凭据的可选 Benchmark）。
- **0.8 新增专项测试**：
  - `Phase08MultiStepVisualAutonomousTest`（6 项全部通过）：
    1. `T01_singleVisionToNotesTodoCalendarEndToEnd`：单次视觉采集 -> Notes + Todo + Calendar 自主多步执行、`WAITING_HANDOFF` 暂停无提前写入、显式审批与检查点零敏感原文泄露。
    2. `T02_multiPageSequentialCaptureSynthesizesSingleNote`：两页顺序采集 -> 两次 `WAITING_HANDOFF` 暂停与续接 -> 重新读取第 1 页（重新触发一次性外传确认）后综合生成 1 篇笔记。
    3. `T03_missingYearAndTimezonePausesForClarificationWhileDateOnlyTodoProceeds`：仅日期待办正常创建，缺年份/时区的日程暂停在 `WAITING_CLARIFICATION`，用户补充后不重拍、不重复待办并完成日程创建。
    4. `T04_restartReanalysisPartialFailureAndOutcomeUnknownPreventDuplicates`：局部失败 + 模拟进程重启恢复 + 相机重新分析产生新 `sourceId`/`version` 均不重复/覆盖已完成笔记，`OUTCOME_UNKNOWN` 拦截恢复。
    5. `T05_fullAutonomousPausesAtHandoffAndStillRequiresExplicitApprovalAfterVision`：`FULL_AUTONOMOUS` 模式下仍在 `WAITING_HANDOFF` 暂停且视觉数据后的所有写入强制要求显式审批。
    6. `T06_promptInjectionRevokedGrantAndExpiredHandoffAreBlockedFailClosed`：图像提示注入拦截（零写入）、暂停期间撤销 `camera.vision` 拦截恢复（零云端请求）、过期交接任务拦截恢复（零云端请求）。
  - `Phase08VisualSessionRecoveryTest`（2 项全部通过，真实回环 HTTP + `AgentSessionController` + `SharedUiInteractionCoordinator`）：
    1. 重复点击 `resumeHandoff` 零重复写入，且 `FULL_AUTONOMOUS` 下仍弹出一次性敏感外传与显式写入审批。
    2. `WAITING_CLARIFICATION` 暂停时用户在聊天框直接回复自动绑定原任务，不触发二次 `prepare_vision`。
  - `VisionTest.dateOnlyTodoDoesNotRequireClockTimeOrTimezone`（通过）：验证仅含完整 ISO 日期的待办不误标 `needsConfirmation=true`，缺年份或有时间缺时区仍严格标为 `true`。

### 2.2 Android API 35 隔离模拟器仪器化测试（`emulator-5554`）

执行命令（在隔离 AVD `paos_api35_arm64_v8a_df5d888d` 上安装全部 5 个正式 APK 与测试 APK 后执行）：

| 测试套件 | 结果 | 耗时 | 覆盖说明 |
| --- | --- | ---: | --- |
| `com.paos.camera.CameraTasksTest` | **2 / 2 PASS** | 0.11s | 队列/并发/过期 + Room `v3 -> v4` 真实 SQLite 迁移保留历史任务与默认 `visionVersion` |
| `com.paos.camera.CameraAppInstrumentedTest` | **18 / 18 PASS** | 11.67s | AI Camera 全部既有摄影 UI、Pro 模式与生命周期回归 |
| `com.paos.phoneagent.Phase08VisualMultiStepE2eTest` | **1 / 1 PASS** | 0.83s | 真实 Binder IPC（Camera + Notes + Todo + Calendar）+ 真实加密 Room 检查点/操作账本 + `WAITING_HANDOFF` + 撤销 `camera.vision` 阻断恢复 + 三应用真实写入与清理 + 检查点零敏感文本 |
| `com.paos.phoneagent.CameraHandoffTest` | **1 / 1 PASS** | 1.85s | 既有摄影任务交接回归 |
| `com.paos.phoneagent.CameraChatTest` | **2 / 2 PASS** | 5.00s | 聊天交接界面、拒绝敏感外传立即终止（零额外重规划请求）与防虚假完成 |
| `com.paos.camera.VisionHostTest` + `com.paos.phoneagent.VisionWorkflowTest` (`fixture`) | **2 / 2 PASS** | 10.94s / 7.21s | 相机前台视觉双击确认、Binder 通信、撤权再授权与 Notes/Calendar/Todo/QA 全流程离线联测 |
| `com.paos.phoneagent.Phase39AutonomousAgentE2eTest` | **2 / 2 PASS** | 5.80s | 既有自主任务规划与检查点 UI 回归 |
| `com.paos.phoneagent.Phase391CrashRecoveryAndClosureE2eTest` | **6 / 6 独立用例 PASS** | 1.48s | 加密检查点、操作账本、崩溃恢复安全回归（注：`verifyLiveUpgradedFromV049State` 需配套旧版种子脚本单独运行，未在本轮重跑历史升级对） |

---

## 3. 未执行与 `PENDING` 项（如实记录）

1. **真实助手模型 + 真实相机视觉模型合成图联合测试**：**`PENDING`** — 当前本地测试环境未提供外部云端大模型及视觉模型 API 凭据（未配置 `PAOS_BENCH_*` / 临时测试管道），未伪造线上模型结果。
2. **Xiaomi 15 Pro 真机升级与实景交互验收**：**`PENDING`** — 本机 USB 检测到 Xiaomi 15 Pro（`2410DPN6CC`，当前已装 `com.paos.camera v0.7.0`），为遵守非破坏性原则及 HyperOS USB 安装二次确认要求，未在未经明确操作确认前覆盖真机应用或写入个人数据；真机实景拍摄、多页采集、补充信息、真机审批与三应用写入待用户授权后安装 `$PAOS_ENV_ROOT/releases/` 中的 0.8.0 APK 开展人工/真机验收。
3. **全量历史 `scripts/e2e-verify.sh` 与跨版本升级对脚本**：本轮在隔离模拟器上运行了上述 34 项核心及回归仪器化用例（并已同步更新 `scripts/e2e-verify.sh` 中的 `CameraTasksTest` 计数与 `Phase08VisualMultiStepE2eTest` 入口），未重跑包含离线 LiteRT-LM 权重及全部早期 Phase 1–3.8 用例的 15 分钟全量脚本。
