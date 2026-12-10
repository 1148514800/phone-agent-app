# PAOS Phase 3.8.1（v0.4.8.1）手机端 MVP 最终交付与安全验收报告

- **目标版本**：`v0.4.8.1`（`versionCode = 16`）
- **独立业务 APK 版本**：
  - `PAOS Notes` (`com.paos.notes`): `v0.1.3`（`versionCode = 4`，0 `INTERNET` 权限）
  - `PAOS Todo` (`com.paos.todo`): `v0.1.2`（`versionCode = 3`，0 `INTERNET` 权限）
  - `PAOS Calendar` (`com.paos.calendar`): `v0.1.2`（`versionCode = 3`，0 `INTERNET` / 0 系统日历权限）
- **基准提交**：`def0806bdae4feff855d9658421bf724265dfdd1`（Phase 3.8 `v0.4.8`）
- **开发/测试环境**：macOS（Apple Silicon，项目隔离环境 `.dev-env/`，JDK 17，Android SDK 35，专用 Android 35 arm64-v8a 模拟器 `emulator-5560`，`-memory 6144`，无 `sudo`、无全局安装）
- **端侧模型与框架**：Google LiteRT-LM `0.8.0` + `Qwen2.5-1.5B-Instruct` INT8（`Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm`，`1.49 GiB`，未打包入 APK、未提交 Git）
- **总体结论**：**`CONDITIONAL PASS`（手机端自动化安全与交付门禁 100% PASS；真机硬件 / 真实第三方云端 API / Android <= 12 持久化仍诚实保持 `BLOCKED`）**

---

## 1. Phase 3.8.1 完成摘要

本阶段严格聚焦手机端 MVP 最终安全收口与交付验收，不扩大无关业务范围：

1. **P1-01 端到端 APP 实例代际安全绑定**：将 `expectedAppInstanceGeneration` 作为 AAP `tools/call` 顶层元数据贯穿 `SecureToolExecutor -> AgentToolCallRequest -> GatewayAgentToolExecutor -> PhoneGateway -> AapClient -> Binder IPC -> AgentAapService / AapDispatcher -> 目标 APP 执行前校验`，彻底移除 `GatewayAgentToolExecutor.queryAppInstanceGeneration()` 的缓存回退，`AgentAapService` 持久化失败采用默认拒绝（返回 `null`），新增标准错误码 `APP_INSTANCE_CHANGED (-32010)`，对不支持 `instanceGeneration` 的旧版 APP 保守禁止自动写重放（`MANUAL_VERIFICATION_REQUIRED`）。
2. **P1-02 凭证持久化失败的全局安全处理**：在 `KeystoreSecretStore`、`ModelConfigStore`、`ModelRoutingPolicy` 与 `OpenAiCompatibleModelProvider` 中建立完整 `CredentialStoreState` 状态机（`READY / MUTATING / UNAVAILABLE / PERSISTENCE_UNCERTAIN`）。即使 Android `SharedPreferences.commit()` 在返回 `false` 前已修改内存，系统仍无条件递增 `cachedRevision`、进入 `PERSISTENCE_UNCERTAIN`、取消全部活跃 `CloudRequestPermit`、**全局失效所有尚未登记的既有旧任务**、阻断所有未验证凭证读取，并在重入设置页明确提示用户重新配置；同时严格本地模式与本地规则任务不受影响。
3. **完整远程写入与 `pm clear` 重放安全测试闭环**：在真实 Android 模拟器上执行了全链路**真 mTLS HTTPS + 配对设备 + 用户审批 + 真实业务写入 + 同键幂等重放 + 同 Gateway 会话内真实 `adb shell pm clear com.paos.notes` + 实例代际轮换校验 + 旧 `operationId` 重放拒绝（`APP_INSTANCE_CHANGED` 且 0 写入）**；并在 JVM 侧完成全部 7 项精准竞态与旧版 APP 测试。
4. **历史记忆隐私闭环审计与加固**：审计并修复了多轮上下文记忆 provenance 传递、确认后发送前修改记忆（`ALLOW_ONCE` 与 `ALLOW_PERSISTENT` 的 `expectedRevision` 绑定）及 `AgentRuntime.filterValidPriorMessages` 实时校验；使用真实 HTTP Trap Server 逐字审计外部请求体，验证前台本地切云端、多轮云端工具调用中断、历史重载、后台任务编辑及删除隔离均实现 **0 记忆标记泄露**。
5. **真实跨版本原地升级验证（`v0.4.7.2 -> v0.4.8.1`）**：通过临时 `git worktree` 检出真实历史提交 `3256103` 构建 `v0.4.7.2`（`versionCode=14`）全套 APK，在模拟器上真实写入笔记/待办/日程/云端配置/本地模型/加密聊天/加密记忆/定时任务/中文语言/旧版 v1 远程权限，使用 `./scripts/install.sh`（`adb install -r`）原地升级至 `v0.4.8.1`（`versionCode=16`），验证全部有效数据与设置完整保留、旧版 v1 远程权限被默认拒绝且未重新触发新手引导。
6. **端侧严格 6/6 工具基准、回答准确性与原生稳定性修复**：将固定 6 项端侧基准断言收紧至严格 `Notes 2/2、Todo 2/2、Calendar 2/2（6/6）`；在 `LiteRtLocalModelProvider` 新增不硬编码、基于真实已授权 `data` 负载的通用结构化工具结果摘要辅助展示，并修复了 `LocalInferenceEngineAdapter` 的原生 `Session.close()` vs `onDone()/onError()` 释放竞态（零崩溃）以及工具调用轮次确定性贪心采样（`topK=1, temperature=0.0`）与 `AgentSessionController` 异步取消后 `isStreaming` 残留清理。
7. **实体手机交付准备**：完善 `./scripts/install.sh`（预安装/安装后版本对比、多设备清晰提示、签名不匹配告警、绝不自动卸载或清数据），新增 12 步实机自验收指南 [`docs/DEVICE_ACCEPTANCE_GUIDE.md`](DEVICE_ACCEPTANCE_GUIDE.md)，同步更新 `protocol/SPEC.md`、`README.md`、`docs/ROADMAP.md`、`docs/SECURITY_AND_PRIVACY.md`、`docs/APP_DEVELOPMENT_GUIDE.md`、`docs/USER_GUIDE.md`。

---

## 2. P1-01 APP 实例代际端到端绑定设计、协议兼容说明与竞态测试

### 2.1 端到端链路与执行前校验

```text
SecureToolExecutor (审批前采集 live genBefore -> 审批后复核 genAfter -> 绑定 expectedAppInstanceGeneration)
  -> AgentToolCallRequest.expectedAppInstanceGeneration
    -> GatewayAgentToolExecutor (仅 live 查询，移除 cached instanceGeneration 回退)
      -> PhoneGateway.callTool(..., expectedAppInstanceGeneration)
        -> AapClient.callToolDetailed(..., expectedAppInstanceGeneration) [JSON-RPC params 顶层元数据]
          -> Binder IPC (UID + 签名证书校验)
            -> AgentAapService (持久化失败 fail-closed 返回 null + 可选 databaseInstanceEpoch() 钩子)
              -> AapDispatcher.handleToolsCall(...)
                 [严格先于任何 handler.execute() 校验 liveInstanceGeneration == expectedAppInstanceGeneration]
                 -> 不一致/缺失：拒绝并返回 -32010 APP_INSTANCE_CHANGED (retryable=false, 0 写入)
```

- **协议向后兼容**：`expectedAppInstanceGeneration` 位于 AAP `tools/call` 的 `params` 顶层元数据，不混入业务工具 `arguments` 或 JSON Schema。旧版省略 `instanceGeneration` 的 APP 仍可正常执行只读工具及首次经审批写入，但 `SecureToolExecutor` 在重放/重试阶段无法证明实例连续性时保守拒绝（`MANUAL_VERIFICATION_REQUIRED`），不会将其误判为安全可自动重放。
- **业务 APK 版本升级**：因 `:android:agent-sdk` 与 `:android:protocol-core` 升级了端到端校验能力，三个独立业务 APK 均同步递增版本（`Notes 0.1.3/vc4`、`Todo 0.1.2/vc3`、`Calendar 0.1.2/vc3`）。

### 2.2 全部 7 项精准竞态与旧版 APP 测试结果（`Phase381CredentialFailureAndInstanceRaceTest#p101_allSevenInstanceGenerationPrecisionRaceAndLegacyAppScenarios`）

| # | 竞态 / 兼容场景 | 预期安全行为 | 实测结果 |
|---|---|---|---|
| 1 | Gateway 检查通过后、Binder 派发前目标 APP 数据被清除（`onBeforeToolCallDispatchForTests` 注入） | 目标 APP `AapDispatcher` 拦截返回 `APP_INSTANCE_CHANGED`，0 写入 | **PASS**（0 写入） |
| 2 | 已构造携带旧 `expectedAppInstanceGeneration=A` 的 Binder 请求，在目标 APP 实际执行前数据被清为 `B` | `AapDispatcher` 执行前直接拒绝 `APP_INSTANCE_CHANGED`，0 写入 | **PASS**（0 写入） |
| 3 | 用户等待写操作审批弹窗期间目标 APP 数据被清除 | 审批通过后复核代际变化，立即拒绝 `APP_INSTANCE_CHANGED`，0 写入 | **PASS**（0 写入） |
| 4 | 实时 `app/describe` 失败而旧缓存 `DiscoveredApp.instanceGeneration` 仍存在 | `queryAppInstanceGeneration()` 返回 `null`（零缓存回退），拒绝重放 | **PASS**（0 重复写入） |
| 5 | 原写操作超时标记 `OUTCOME_UNKNOWN`，随后目标 APP 数据被清除再尝试重试 | 重试校验代际变化被拒绝 `APP_INSTANCE_CHANGED`，新实例 0 写入 | **PASS**（0 写入） |
| 6 | 不支持 `instanceGeneration`（返回 `null`）的旧版 APP 首次写入后触发自动重放 | 首次审批写入兼容成功；后续自动重放保守拒绝 `MANUAL_VERIFICATION_REQUIRED` | **PASS**（1 初始写入，0 重放） |
| 7 | 正常进程重启 / 覆盖升级保留同一 `instanceGeneration` 下的同键重放 | 合法幂等重放返回 `REPLAYED`，业务数据仍为 1 条（0 重复） | **PASS**（`REPLAYED`，1 条记录） |

---

## 3. P1-02 凭证持久化失败状态机与全局失效设计及 10 项测试

### 3.1 `CredentialStoreState` 状态机与并发边界

- **四态定义**（`android/agent-core/ModelRoutingPolicy.kt`）：`READY`、`MUTATING`、`UNAVAILABLE`、`PERSISTENCE_UNCERTAIN`。
- **关键安全不变量**：
  1. 在 `KeystoreSecretStore` 中，即使模拟真实 Android `SharedPreferencesImpl`（先改内存 `mMap` 再返回 `commit() == false`），`cachedRevision` 依然**无条件递增**并切入 `PERSISTENCE_UNCERTAIN`，同时持久化 `persistence_uncertain_v1 = true` 标记以跨重启保持阻断。
  2. 状态非 `READY` 时，`readCredentialSnapshot*` 与 `hasApiKeyBoundTo` 一律返回 `null` / `false`，禁止读取任何未验证的内存 SharedPreferences 凭证。
  3. 任意 API Key 保存、替换、清除或配置提交失败，立即调用 `DefaultModelRoutingPolicy.invalidateCredentialsForPersistenceFailure(...)`：在快锁 `stateLock` 内原子递增 `revision` 与 `credentialRevision`、清空 `cloudProviderFingerprint`、置 `credentialState = PERSISTENCE_UNCERTAIN`，**在锁外**取消并断开所有活跃 `CloudRequestPermit`（绝不在全局锁内执行阻塞网络 I/O），并因版本递增而全局阻断**所有尚未登记的既有旧任务**。
  4. Settings 页面在 `PERSISTENCE_UNCERTAIN` 时显示醒目双语警告横幅（`settings_credential_uncertain_warning`），要求用户显式重新输入保存或清除凭证；恢复为 `READY` 后仅新创建任务可用，已失效旧任务永不复活。
  5. 严格 `LOCAL` 模式与本地规则任务完全不受凭证状态异常影响。

### 3.2 全部 10 项强制测试结果（`Phase381CredentialFailureAndInstanceRaceTest#p102_allTenCredentialPersistenceFailureScenariosAgainstRealHttpTrapServer`，真实 HTTP Trap Server 验证）

| # | 强制测试场景 | 预期结果 | 实测 HTTP 命中 | 结果 |
|---|---|---|---|---|
| 1 | 模拟 `commit() == false` 但内存已修改为新 API Key | 进入 `PERSISTENCE_UNCERTAIN`，禁止读取新/旧密钥 | 0 次非法请求 | **PASS** |
| 2 | 持久化失败前已创建、**尚未登记** `CloudRequestPermit` 的旧任务尝试发送 | `AUTHORIZATION_REVOKED`，禁止获取 Permit | 0 次非法请求 | **PASS** |
| 3 | 持久化失败前已创建的旧后台主动 AI 任务尝试发送 | `AUTHORIZATION_REVOKED`，被阻断 | 0 次非法请求 | **PASS** |
| 4 | 清除 API Key 时持久化失败 | 进入 `PERSISTENCE_UNCERTAIN`，旧任务被阻断 | 0 次非法请求 | **PASS** |
| 5 | 保存 Provider 配置（`ModelConfigStore`）提交失败 | 进入 `PERSISTENCE_UNCERTAIN`，阻断云端调用 | 0 次非法请求 | **PASS** |
| 6 | 已处于 `REGISTERED` 状态的活跃 Permit 遭遇持久化失败（精准同步屏障） | 立即取消 Permit，0 活跃 Permit 泄漏 | 0 次额外请求 | **PASS** |
| 7 | 模拟进程重启后重新加载 `KeystoreSecretStore` 与 `ModelConfigStore` | `PERSISTENCE_UNCERTAIN` 状态跨重启持久保持，未验证配置不可静默恢复 | 0 次非法请求 | **PASS** |
| 8 | 仅尝试保存配置而不重输/核验新 API Key | 明确拒绝静默恢复，保持 `PERSISTENCE_UNCERTAIN` | 0 次非法请求 | **PASS** |
| 9 | 重新输入并成功持久化有效 API Key 恢复至 `READY` | 新任务携带新密钥合法通过；此前失效旧任务仍被拒绝（永不复活） | 仅新任务 1 次合法命中 | **PASS** |
| 10 | `PERSISTENCE_UNCERTAIN` 状态下切换/运行严格 `LOCAL` 模式与本地规则 | 严格本地策略评估正常可用，不受云端凭证故障波及 | 0 次云端请求 | **PASS** |

---

## 4. 完整远程写入、真实 `pm clear` 与重放端到端测试结果

- **测试类与方法**：`Phase381FinalAcceptanceE2eTest#test1_e2eRealMtlsRemoteWriteReplayThenPmClearRejectsOldOperation`（在 `./scripts/e2e-verify.sh` 中自动由宿主机协同执行真实 `adb shell pm clear com.paos.notes`）
- **真实执行证据（Logcat）**：
  ```text
  12-11 00:44:21.681 11214 11230 I PAOS_PHASE381_MTLS_PMCLEAR: PASS
    genBefore=inst-81d7097a-5e6c-4dd4-b77b-efff5a1a1d1f
    genAfter=inst-4348607e-159a-4333-bdcd-41cece65c552
    approvalCount=1
    postClearError=APP_INSTANCE_CHANGED:Remote replay refused: 'PAOS Notes' instance generation changed since original execution (app data may have been cleared); manual verification required.
    notesCountAfterClear=0
  ```
- **全链路验证项**：
  1. 真实 `PhoneNetworkServer`（AndroidKeyStore EC P-256 证书，TLSv1.2/1.3 双向 mTLS）+ 真实 `HttpsDeviceClient`（独立 EC P-256 客户端证书，完成配对与 v2 完整身份绑定权限授予）。
  2. 远程提交 `notes.create`（稳定 `operationId`）-> 触发真实审批协调器用户确认（`approvalCount=1`）-> Notes Room 数据库实库落盘 1 条记录。
  3. 同 `operationId` 经真实 mTLS 再次提交 -> 返回 `REPLAYED`，不重复弹审批，Notes 实库仍为 1 条（0 重复写入）。
  4. **保持同一 `PhoneGateway`、`SecureToolExecutor` 与 `PhoneNetworkServer` 会话存活**，宿主机执行真实 `adb shell pm clear com.paos.notes`。
  5. 确认实时 `queryLiveAppInstanceGeneration("paos.notes")` 发生轮换（`inst-81d7...` -> `inst-4348...`）。
  6. 经真实 mTLS 重提旧 `operationId` -> 被拒绝返回 `APP_INSTANCE_CHANGED`，且清空后的 Notes Room 数据库记录数严格为 **`0`**。

---

## 5. 历史记忆隐私闭环审计与测试结果

### 5.1 审计发现与修复点

1. **确认后发送前修改记忆防护（6.2）**：
   - `MemoryLifecycleManager.grantForegroundCloudAccess(...)` 新增 `expectedRevision: Int? = null` 校验，防止确认弹窗展示 `r1` 期间用户编辑为 `r2` 后点击「持久允许」误授权未审阅的 `r2`。
   - `AgentSessionController.resolveAuthorizedMemoryContextForTurn(...)` 在 `ALLOW_ONCE` 返回后实时重查 `repository.getById(...)` 校验活跃状态、`revision`、分类与敏感词过滤，任何修订变化均阻止发送。
2. **多轮上下文记忆 Provenance 传递与实时复核（6.1）**：
   - `AgentRuntime.AgentRunExecutionPolicy` 新增 `priorMemoryTokenValidator`，并在 `filterValidPriorMessages(...)` 中强制剔除 `oneTimeMemoryScoped` 以及任何未通过实时校验的 `memoryProvenance` 历史消息（默认拒绝）。
   - `AgentSessionController` 在 `priorSnapshot` 过滤、多轮 `combinedLivePolicyRecheck`、`activeRunMemoryIds` 以及保存至 `sessionHistory` / 加密 Room 历史时全面传递并实时校验前序轮次依赖的记忆 `(memoryId, revision, providerFingerprint)`。
3. **删除记忆与删除聊天记录清晰分离（6.3）**：
   - 删除/停用记忆立即阻断后续检索与派生内容外发云端、撤销旧授权，同时完整保留用户本人的历史提问消息、无关会话与 Notes/Todo/Calendar 业务数据。

### 5.2 真实 HTTP Trap Server 隐私闭环测试结果

- **JVM 专项测试**：`Phase381MemoryPrivacyClosureTest`（2 个综合测试方法，覆盖 6.1/6.2/6.3 全部子场景，逐字节检查所有到达真实 `ServerSocket` HTTP Trap Server 的请求体）：
  - 本地模型读取本地记忆后切至云端（拒绝云端记忆授权）：云端请求体含 **0** 个本地记忆标记（PASS）。
  - 云端多轮工具调用中途停用 Turn 1 引用的记忆：Turn 2 第 2 轮云端请求在发出前即被 `POLICY_REVOKED` 中断，Turn 3 请求体含 **0** 个已撤销记忆标记（PASS）。
  - 上下文裁剪与 `filterValidPriorMessages`：含 `oneTimeMemoryScoped` 或失效 `memoryProvenance` 的历史消息在发往云端前被 100% 剔除（PASS）。
  - 确认弹窗打开后编辑记忆（`ALLOW_ONCE` 与 `ALLOW_PERSISTENT`）：均实现 **0** 泄露且不生成未审阅新版本持久授权（PASS）。
  - 切换云端 Provider（Provider A -> Provider B）：Provider B 收到 **0** 个仅授权给 A 的记忆标记（PASS）。
  - 后台主动任务记忆修订变化：编辑记忆后 `filterAuthorizedForBackgroundTask` 立即失效旧版本授权（PASS）。
  - 删除记忆隔离：后续云端请求 **0** 泄露，用户原始聊天提问与无关消息保持完整（PASS）。
- **Android 模拟器实库 E2E**：`Phase381FinalAcceptanceE2eTest#test2_e2eRealAndroidMemoryHistoryReloadAndEditRevocationTrapCheck`（真实 Room 加密记忆库 + Room 加密会话库 + `LoopbackMockHttpServer`）：
  - `PAOS_PHASE381_MEM_E2E: PASS capturedBodies=3 zeroLeaksVerified=true`（历史重载只读隔离、确认后修改阻断、删除记忆保留用户原提问均通过）。

---

## 6. 真实跨版本升级测试结果（`v0.4.7.2 -> v0.4.8.1`）

- **执行命令**：`./scripts/verify-upgrade-v0472.sh`
- **构建来源**：通过临时 `git worktree` 检出真实历史提交 `325610342e00829b01052f2333a08cb200972f7f` 构建真实 `v0.4.7.2` APK，与当前工作区构建的 `v0.4.8.1` APK 使用同一项目签名密钥。
- **升级方式**：严格通过 `./scripts/install.sh --serial emulator-5560 --launch`（`adb install -r` 原地覆盖安装，**零卸载、零 `pm clear`**）。

### 6.1 升级前后实测版本号

| 包名 | 升级前（`v0.4.7.2`） | 升级后（`v0.4.8.1`） |
|---|---|---|
| `com.paos.phoneagent` | `versionName=0.4.7.2 (versionCode=14)` | `versionName=0.4.8.1 (versionCode=16)` |
| `com.paos.notes` | `versionName=0.1.2 (versionCode=3)` | `versionName=0.1.3 (versionCode=4)` |
| `com.paos.todo` | `versionName=0.1.1 (versionCode=2)` | `versionName=0.1.2 (versionCode=3)` |
| `com.paos.calendar` | `versionName=0.1.1 (versionCode=2)` | `versionName=0.1.2 (versionCode=3)` |

### 6.2 升级后 10 项数据与安全验证结果（`Phase381FinalAcceptanceE2eTest#test3`）

```text
12-10 22:18:00.285  4128  4146 I PAOS_PHASE381_UPGRADE_V0472: REAL_UPGRADE_PASS
  notes=2 todos=3 events=3 convs=1 memories=1 tasks=1 peers=1 legacyV1Rejected=1
  localModel=Qwen2.5-1.5B-Instruct locale=zh
  notesGen=inst-8d2adfd9-6e9f-4e41-a964-94e4fd37b4cd
  todoGen=inst-d44d95cd-5606-473f-ac83-514491fa21fb
  calGen=inst-0a6a8178-aac3-4041-8abf-15b736ea2a44
```

- 笔记（2）、待办（3）、日程（3）、加密聊天历史（1）、加密长期记忆（1）、定时任务（1）、已配对远程设备（1）、云端配置与 AndroidKeyStore API Key、本地已导入 `Qwen2.5-1.5B-Instruct` 模型、本地三 APP 权限与简体中文（`zh`）偏好 **100% 完整保留**。
- `v0.4.7.2` 遗留的 v1 远程权限（缺少 `targetDeviceId`/`targetAppScopeKey`/`toolDefinitionHash`）被自动默认拒绝（`legacyV1Rejected=1`，`isToolAllowed == false`）。
- 三个升级后业务 APP 均正确暴露独立 `instanceGeneration`。
- 老用户首次启动新版本自动跳过新手引导（`onboardingStore.isCompleted() == true`）。

---

## 7. 端侧 6/6 工具调用基准与最终回答准确性统计

在完整 `./scripts/e2e-verify.sh` 回归中运行真实 `Qwen2.5-1.5B-Instruct` INT8（LiteRT-LM `0.8.0`，严格 `LOCAL` 模式，`cloudHits = 0`，`activePermits = 0`）：

### 7.1 固定基准 6 项（严格断言 `Notes 2/2`, `Todo 2/2`, `Calendar 2/2`）

| # | 业务域 | 预期工具 | 实际工具与状态 | Schema 校验 | 原始 1.5B 回复命中标记 | 结构化摘要辅助 | 最终用户回复精确命中 | 云端请求 |
|---|---|---|---|---|---|---|---|---|
| 1 | Notes | `notes.list` | `paos.notes/notes.list:SUCCESS` | PASS | `true` | `false` | **`true`** | 0 |
| 2 | Notes | `notes.list` | `paos.notes/notes.list:SUCCESS` | PASS | `true` | `false` | **`true`** | 0 |
| 3 | Todo | `todo.list` | `paos.todo/todo.list:SUCCESS` | PASS | `true` | `false` | **`true`** | 0 |
| 4 | Todo | `todo.list` | `paos.todo/todo.list:SUCCESS` | PASS | `true` | `true` | **`true`** | 0 |
| 5 | Calendar | `calendar.list` | `paos.calendar/calendar.list:SUCCESS` | PASS | `true` | `false` | **`true`** | 0 |
| 6 | Calendar | `calendar.list` | `paos.calendar/calendar.list:SUCCESS` | PASS | `true` | `false` | **`true`** | 0 |

- **固定基准工具调用成功率**：**`6/6`（100%：Notes `2/2`、Todo `2/2`、Calendar `2/2`）**
- **固定基准最终回答精确命中率**：**`6/6`（100%，零编造条目）**

### 7.2 开放式自然语言 3 项（独立统计）

| # | 自然语言提问 | 预期工具 | 实际工具与状态 | 最终回复精确命中 | 客观说明 |
|---|---|---|---|---|---|
| 7 | 「我之前记了什么东西，翻一下笔记」 | `notes.list` | `paos.notes/notes.list:SUCCESS` | **`true`** | 准确返回真实笔记 |
| 8 | 「今天还有哪些事情没做完？」 | `todo.list` | `paos.todo/todo.list:SUCCESS` | **`true`** | 准确过滤并返回当日待办 |
| 9 | 「我今天下午有什么安排吗？」 | `calendar.list` | `paos.calendar/calendar.list:SUCCESS` | **`false`** | 工具成功调用，但 1.5B 模型偶发生成较窄的下午查询区间导致该区间返回空（回复 11 字，诚实告知无安排、零编造） |

- **开放式工具调用成功率**：**`3/3`（100%）**
- **开放式最终回答精确命中率**：**`2/3`（66.7%）**

### 7.3 端侧性能实测与稳定性修复说明

- 模拟器端侧基准实测（`PAOS_PHASE37_BENCHMARK`）：导入 `2013 ms`、加载 `2391 ms`、TTFT `1946 ms`、解码速度 `25.64 chunks/s`（`actualOutputTokens = null`，诚实区分 `chunks/s` 与真实 tokenizer 计数）、PSS 加载后 `2080 MB` / 推理峰值 `3212 MB` / 卸载后回落 `227 MB`。
- 同步修复了在连续多轮端侧测试中暴露的 **LiteRT-LM 原生 `Session.close()` vs `onDone()/onError()` 竞态崩溃**（通过 `callbackExitedLatch` 等待原生回调线程退出后再销毁 `Session`，全量 24+ 次连续推理实现零崩溃），以及工具调用轮次确定性贪心采样（`topK=1, temperature=0.0`）和 `AgentSessionController` 异步撤销时 `isStreaming` 状态清理。

---

## 8. 手机端 UI/UX 与多语言打磨记录

- 保持现有 5 个一级页面信息架构（Chat / Apps / Tasks / Memory / Settings）与深浅色主题不变。
- Settings 页面新增凭证持久化异常状态（`PERSISTENCE_UNCERTAIN`）的中英文高优先级风险提示横幅（`settings_credential_uncertain_warning`），明确引导用户重新配置 API Key 而非静默失败。
- `LiteRtLocalModelProvider.buildSupplementalToolResultDigest` 支持根据用户语言自动以简体中文（`查询结果明细（共 N 项）`）或英文（`Retrieved items (N)`）补充结构化条目明细，避免 1.5B 模型总结过短遗漏真实条目。
- Phase 3.8 的 9 张中英文/深浅色界面截图在全量回归中全部正常生成与核验通过，未发现截断、崩溃或文本溢出问题。

---

## 9. 安装脚本与实体手机验收状态

- **安装/升级脚本 [`scripts/install.sh`](../scripts/install.sh)**：
  - 支持 `--serial <adb-serial>`、`--build`、`--launch`；
  - 严格按 `Phone Agent -> Notes -> Todo -> Calendar` 顺序执行 `adb install -r`；
  - 安装前与安装后清晰打印 4 个 APK 的 `versionName` 与 `versionCode`；
  - 检测 `unauthorized` / `offline` / 多设备冲突及 `INSTALL_FAILED_UPDATE_INCOMPATIBLE` 并给出清晰指引；
  - **绝不**自动卸载应用或执行 `pm clear`。
- **实体手机自验收指南**：已交付 12 步完整操作手册 [`docs/DEVICE_ACCEPTANCE_GUIDE.md`](DEVICE_ACCEPTANCE_GUIDE.md)。
- **实体 Android 手机验收状态**：执行 `source scripts/env.sh && adb devices -l` 返回空列表（当前开发环境未连接任何实体 Android 手机），因此**实体手机真机验收及 Criterion O 诚实保持 `BLOCKED`**，绝不以模拟器结果替代真机测试。

---

## 10. 实际执行命令与完整测试统计

| 验证项目 | 实际执行命令 | 独立用例数 | 执行总数 | 结果 |
|---|---|---|---|---|
| 4 APK + Desktop CLI 构建 | `./scripts/build.sh` | — | — | **PASS** |
| 全模块 JVM / 单元测试 | `./scripts/test.sh --jvm-only` | **174** | **174** | **174 / 174 PASS**（0 failed, 0 skipped） |
| 真实跨版本升级（`v0.4.7.2 -> v0.4.8.1`） | `./scripts/verify-upgrade-v0472.sh` | **1**（含 4 项 v0.4.7.2 实库造数） | **1**（post-upgrade verifier） | **PASS** |
| 全量 Android 模拟器 E2E（Phase 0–3.8.1） | `./scripts/e2e-verify.sh` | **80** | **82** | **82 / 82 PASS**（含真 mTLS + `pm clear`、真断网、真 WorkManager、Logcat 零泄露） |
| **合计自动化测试** | — | **255 项独立测试** | **257 次执行** | **100% PASS（0 失败，0 崩溃，0 泄露）** |

JVM 模块明细（共 174 项）：`agent-core` (43)、`phone-agent` (45)、`transport-https` (19)、`model-openai-compatible` (18)、`apps/calendar` (9)、`memory-core` (7)、`network-core` (7)、`protocol-core` (7)、`phone-gateway` (6)、`transport-binder` (5)、`apps/todo` (2)、`desktop-cli` (2)、`agent-sdk` (1)、`app-locale` (1)、`apps/notes` (1)、`desktop-gateway` (1)。

---

## 11. 已知限制与客观安全边界

1. **已发送至外部服务的数据不可撤回**：客户端撤销云端授权或取消 `CloudRequestPermit` 只能阻止后续请求并尽最大努力中断当前 TCP/TLS 连接，**无法追回已经到达第三方云端 API 或远端设备的数据**。
2. **1.5B 端侧模型能力边界**：`Qwen2.5-1.5B-Instruct` INT8 当前仅开放经验证的只读工具调用（`supportsWriteTools = false`），写操作与删除操作在严格本地模式下会被代码层明确拦截；在开放式模糊时间表达（如「今天下午」）下仍可能偶发窄区间过滤导致单次漏召回（零编造）。
3. **不支持 `instanceGeneration` 的旧版第三方 APP**：无法提供跨数据清除的自动写重放连续性证明，PAOS 会保守要求人工核验（`MANUAL_VERIFICATION_REQUIRED`），不自动重放。
4. **后台主动任务与 Android 省电策略**：本阶段不申请精确闹钟或忽略电池优化权限，不保证秒级/分钟级精确触发，且严格本地模式下后台 AI 任务会标记 `SKIPPED`（本地规则任务离线照常可用）。

---

## 12. 未验证项与 `BLOCKED` 清单（诚实声明）

以下 3 项因缺乏外部物理硬件、真实商业云端 API 凭证或旧版系统镜像，继续诚实保持 **`BLOCKED`**，不以模拟器或本地 Loopback Trap 冒充通过：

1. **实体 Android 手机硬件验收（含 Criterion O 局域网 mTLS、真机 NPU/GPU/温控/长时间 WorkManager Doze、真机升级）**：`BLOCKED`（待用户在真机按 [`docs/DEVICE_ACCEPTANCE_GUIDE.md`](DEVICE_ACCEPTANCE_GUIDE.md) 完成 12 步自验收）。
2. **真实第三方云端模型 API 联调（非 Loopback Mock/Trap）**：`BLOCKED`（待用户填入真实商业 API Key 验证）。
3. **Android 12 及以下（API 26–32）Per-App 语言持久化实机/AVD 验收**：`BLOCKED`（当前隔离环境仅部署 API 35 AVD）。

---

## 13. 与 Phase 3.8 审核问题的逐项对照关闭状态

| 审核问题编号 | 问题描述 | Phase 3.8.1 修复与验证闭环 | 当前状态 |
|---|---|---|---|
| **P1-01** | `AgentToolCallRequest` 未携带 `expectedAppInstanceGeneration`，目标 APP 执行前未校验代际且 Gateway 存在缓存回退 | 端到端贯穿至 `AapDispatcher` 执行前校验（`-32010 APP_INSTANCE_CHANGED`）、移除缓存回退、`AgentAapService` 持久化失败 fail-closed、7 项精准竞态测试 + 真实 mTLS + `pm clear` 全链路 E2E 全部 PASS | **CLOSED** |
| **P1-02** | `SharedPreferences.commit()` 返回 `false` 但已修改内存时，旧任务（尤其尚未登记 Permit 者）可能绕过失效或读取未验证新 Key | 引入 `CredentialStoreState` (`PERSISTENCE_UNCERTAIN`)、失败仍递增 `cachedRevision`、全局失效所有已登记及未登记旧任务、阻断读取且跨重启保持，10 项真实 HTTP Trap 测试全部 PASS | **CLOSED** |
| **P1（远程重放全链路）** | 缺少单测外真实 mTLS + 真实 `pm clear` + 同会话重放拒绝端到端验证 | `Phase381FinalAcceptanceE2eTest#test1` 实测真 mTLS + 真审批 + 合法 `REPLAYED` + 同会话 `pm clear com.paos.notes` + 重放拒绝 `APP_INSTANCE_CHANGED`（0 写入）PASS | **CLOSED** |
| **P1（历史记忆隐私）** | 需闭环验证多轮上下文、本地切云端、确认后改记忆、历史重载与删除隔离 | 补齐 `expectedRevision` 授权绑定、多轮传递 provenance 与 `priorMemoryTokenValidator`，JVM + Android 真实 HTTP Trap Server 审计 0 泄露 PASS | **CLOSED** |
| **P2（真跨版本升级）** | 上阶段仅做同版本覆盖安装，未验证真实跨版本升级 | `./scripts/verify-upgrade-v0472.sh` 实测真实历史提交 `v0.4.7.2 (14) -> v0.4.8.1 (16)` 原地升级，10 项数据/安全/旧版 v1 拒绝/跳过引导验证全部 PASS | **CLOSED** |
| **P2（端侧 6/6 与回答准确性）** | 固定基准此前存在 `>=1/2` 宽松断言，未单独考核最终回答准确性 | 收紧至严格 `Notes 2/2, Todo 2/2, Calendar 2/2 (6/6)`，新增通用结构化工具结果摘要与独立回答准确率统计（固定 6/6，开放 2/3）PASS | **CLOSED** |

---

## 14. 手机端 MVP 结论与实体机验收建议

- **手机端 MVP 结论**：在软件架构、协议边界、跨 APP 隔离、端云模型授权、凭证持久化安全、APP 实例代际防重放、历史记忆隐私闭环、真实跨版本原地升级及端侧工具调用方面，**PAOS `v0.4.8.1` 已达到手机端 MVP 自动化交付标准（`CONDITIONAL PASS`）**。
- **下一步建议**：建议用户使用真实 Android 手机（Android 10+，推荐 ≥ 8 GB RAM）按 [`docs/DEVICE_ACCEPTANCE_GUIDE.md`](DEVICE_ACCEPTANCE_GUIDE.md) 完成 12 步实机自验收（重点实测飞行模式端侧推理速度/发热、真机语音输入、真实商业云端 API 联调与覆盖升级）。

---

## 15. 是否具备进入 Phase 4 的条件

- **软件安全门禁**：此前所有 Phase 3.1 / 3.7.x / 3.8 / 3.8.1 遗留的 P0/P1 安全问题均已通过真实 mTLS、真实 Binder、真实 HTTP Trap Server 与真实 `pm clear` 自动化测试 **全部关闭（CLOSED）**。
- **进入 Phase 4 前置建议**：软件层已完全具备进入 Phase 4 的技术与安全基础；但在正式启动 Phase 4（外部 Harness / Agent-Ailoop / MCP 生态接入）前，仍建议由用户在实体 Android 手机上完成一次真实硬件验收（解除 Criterion O 与真实商业云端 API 的 `BLOCKED` 状态），以确认真机日常可用性。

---

## 16. 关键新增与修改文件清单

- **P1-01 端到端 APP 实例代际绑定**：
  - `android/protocol-core/src/main/kotlin/com/paos/protocol/AapErrors.kt`
  - `android/protocol-core/src/main/kotlin/com/paos/protocol/AapTransport.kt`
  - `android/protocol-core/src/main/kotlin/com/paos/protocol/AapDispatcher.kt`
  - `android/agent-sdk/src/main/kotlin/com/paos/sdk/AgentAapService.kt`
  - `android/agent-core/src/main/kotlin/com/paos/agent/core/AgentToolExecutor.kt`
  - `android/agent-core/src/main/kotlin/com/paos/agent/core/SecureToolExecutor.kt`
  - `android/phone-gateway/src/main/kotlin/com/paos/gateway/PhoneGateway.kt`
  - `android/phone-gateway/src/main/kotlin/com/paos/gateway/GatewayAgentToolExecutor.kt`
- **P1-02 凭证持久化失败状态机与全局失效**：
  - `android/agent-core/src/main/kotlin/com/paos/agent/core/ModelRoutingPolicy.kt`
  - `android/phone-agent/src/main/kotlin/com/paos/phoneagent/security/KeystoreSecretStore.kt`
  - `android/phone-agent/src/main/kotlin/com/paos/phoneagent/security/ModelConfigStore.kt`
  - `android/phone-agent/src/main/kotlin/com/paos/phoneagent/ui/MainActivity.kt`（及 `values/strings.xml`、`values-zh-rCN/strings.xml`）
- **历史记忆隐私闭环、端侧摘要与原生稳定性修复**：
  - `android/memory-core/src/main/kotlin/com/paos/memory/MemoryLifecycleManager.kt`
  - `android/agent-core/src/main/kotlin/com/paos/agent/core/AgentRuntime.kt`
  - `android/phone-agent/src/main/kotlin/com/paos/phoneagent/session/AgentSessionController.kt`
  - `android/phone-agent/src/main/kotlin/com/paos/phoneagent/localmodel/LiteRtLocalModelProvider.kt`
  - `android/phone-agent/src/main/kotlin/com/paos/phoneagent/localmodel/LocalInferenceEngineAdapter.kt`
- **新增自动化测试与验证脚本**：
  - `android/phone-agent/src/test/kotlin/com/paos/phoneagent/Phase381CredentialFailureAndInstanceRaceTest.kt`
  - `android/phone-agent/src/test/kotlin/com/paos/phoneagent/Phase381MemoryPrivacyClosureTest.kt`
  - `android/phone-agent/src/androidTest/kotlin/com/paos/phoneagent/Phase381FinalAcceptanceE2eTest.kt`
  - `scripts/verify-upgrade-v0472.sh`
  - `scripts/install.sh`、`scripts/build.sh`、`scripts/e2e-verify.sh`、`scripts/emulator.sh`
- **版本与文档**：
  - `android/phone-agent/build.gradle.kts` (`0.4.8.1 / 16`)、`android/apps/notes/build.gradle.kts` (`0.1.3 / 4`)、`android/apps/todo/build.gradle.kts` (`0.1.2 / 3`)、`android/apps/calendar/build.gradle.kts` (`0.1.2 / 3`)
  - `docs/PHASE3_8_1_REPORT.md`、`docs/DEVICE_ACCEPTANCE_GUIDE.md`、`protocol/SPEC.md`、`README.md`、`docs/ROADMAP.md`、`docs/SECURITY_AND_PRIVACY.md`、`docs/APP_DEVELOPMENT_GUIDE.md`、`docs/USER_GUIDE.md`
