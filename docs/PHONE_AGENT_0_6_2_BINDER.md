# Phone Agent v0.6.2 Binder 排队撤权与执行回执专项报告

生产快照：`e278fd421c84e9221fd44854d0234e88942b565f`（`Phone Agent 0.6.2 / 30`）。
验证范围：真实 `AndroidPackageEndpointDiscovery`、`BinderAapTransport`、`BoundedIpcExecutor`、`PhoneGateway`、`GatewayAgentToolExecutor`、`SecureToolExecutor` 与 `SharedPrefsPermissionStore`，在 Robolectric 宿主环境与进程内合成 AIDL 上通过可控同步屏障（`CountDownLatch`）确定性复现并发窗口。**本测试不替代真实 Android 跨进程 Binder 设备验收。**

---

## 一、基线问题复现（v0.6.1 `d4a7332`）

在修改任何生产代码前，使用同步屏障占满目标包 `com.paos.notes` 的全部 2 个每包 IPC 槽位，使第 3 个请求停留在 `BoundedIpcExecutor` 队列中，随后撤销对应权限并释放阻塞：

| 基线用例（v0.6.1 `d4a7332`） | 预期行为 | 修改前实测结果 | 结论 |
| --- | --- | --- | --- |
| `writeRevokedWhileQueuedNeverWritesAndDoesNotMarkUnknown` | 拒绝（`DENIED_PERMISSION`），`writeCalls = 0`，无对象创建 | 返回 `SUCCESS`，实际写入 `note-1`（`expected:<DENIED_PERMISSION> but was:<SUCCESS>`） | **缺陷复现确认** |
| `readRevokedWhileQueuedNeverDispatchesToBinder` | 拒绝（`PERMISSION_DENIED`），不派发给远端 Binder | 放行并执行远端读取（`Queued read must fail after revocation`） | **缺陷复现确认** |

根因：`PhoneGateway.callTool()` 在进入 `BoundedIpcExecutor` 之前获取权限快照 `CallerContext.grantedPermissions`；请求排队期间权限撤销后，工作线程仅在 `beforeDispatch()` 复核包签名/版本、在 `onSubmitted()` 复核连接代际，但仍将排队前的旧权限数组传给了 `handle.binder.execute()`。

---

## 二、并发边界与线性化设计

遵循“复用现有网关、权限与 Binder 机制，不在等待远端 Binder 返回期间持有全局权限锁”原则，在四个已有类上完成最小闭环：

1. **单调撤权纪元（`PermissionStore.kt`）**：
   - 新增 `revocationEpoch(identity, permissions): Long`，并在 `InMemoryPermissionStore` 与 `SharedPrefsPermissionStore` 中对单个 `(scope, permission)` 撤权和 `revokeAll(identity)` 维护无锁读取的 `AtomicLong` 计数（`SharedPrefsPermissionStore` 仅在 `commit()` 成功后递增）。
   - `PhoneGateway.callTool()` 在调用入口记录 `initialRevocationEpoch`；在派发边界读取实时授权集合 **之后** 再次读取 `revocationEpoch`。若排队期间发生“撤销后立即重新授予”，旧请求的纪元不匹配，仍会被确定性拒绝；撤权后发起的新请求拿到新纪元，正常通过。
2. **派发边界线性化（`BinderAapTransport.kt` + `BoundedIpcExecutor.kt`）**：
   - 新增 `DispatchAuthorizationResult`（`Allowed` / `Denied` / `Unavailable`）与 `PinnedBinderTransport.withDispatchAuthorization(authorize, onConfirmedNotDispatched)`。
   - 执行严格顺序：
     1. 队列等待（`target.limit.acquire()` + `semaphore.acquire()`）——不持任何授权/状态锁。
     2. `beforeDispatch()` 执行 `PackageIdentityVerifier.verifyTargetApp()`——在 `gate` 外执行，不阻塞取消门。
     3. 进入 `BoundedIpcExecutor` 的 `synchronized(gate)`，检查 `!expired()`；随后调用 `onSubmitted()`，在 `synchronized(stateLock)` 内一次性线性化核验：
        - 连接代际未变且 `service === handle.binder && isBinderAlive`；
        - 调用 `authorizeAtDispatch(caller)`：校验调用者身份、上层实时策略（`AgentRuntime.liveDenial` / `SecureToolExecutor.isRequestAlive` / 远端 `PRE_DISPATCH` 校验）、`!route.retired && isConnected()`、身份注册表属主 `ownerPrincipalOf`、`!permissionStore.loadFailed`、实时有效授权集覆盖 `requiredPermissions`，以及 `revocationEpoch == initialRevocationEpoch`；
        - 仅在全部通过后生成最新 `livePermissions` 数组并置 `submitted.set(true)`。
     4. 释放 `stateLock` 与 `gate` 后，才执行 `handle.binder.execute(requestJson, livePermissions)`——**绝不在远端 Binder 调用期间持有任何锁**。
   - 锁层级严格单调：`gate -> stateLock -> (identityRegistryStore / lock-free permissionStore / callerAuthorizeAtDispatch)`，无反向持锁路径。
   - 若 `authorizeAtDispatch` 返回 `Denied`，抛出 `DispatchDenied` 返回 `PERMISSION_DENIED`（`dispatched=false, outcomeUnknown=false`）且**不销毁健康连接**；若返回 `Unavailable`，按原语义失效旧代际。
3. **未派发与已派发、取消与超时的严格区分（`BinderAapTransport.kt` + `PhoneGateway.kt` + `ToolReceipts.kt` + `SecureToolExecutor.kt`）**：
   - 当调用在排队或 `beforeDispatch()` 期间被取消或超时，`BoundedIpcExecutor` 的 `finally` 先在 `synchronized(gate)` 中置 `closed = true`，保证迟到工作者无法再进入 `onSubmitted()`。
   - 随后 `BinderAapTransport` 捕获 `TimeoutCancellationException` / `CancellationException` 时检查 `!submitted.get()`：因存在 `gate` 的 happens-before 边，此时 `!submitted.get()` 数学上证明远端 `execute()` 未执行且永不会迟到执行，遂回调 `onConfirmedNotDispatched()`（免疫 Kotlin `withContext`/`withTimeout` 对取消异常类型的重写）。
   - `ToolReceipts.invokeBound()` 与 `SecureToolExecutor.dispatchPreApprovedWriteLocked()` 仅在 `confirmedNotDispatched.get() == true` 时将排队取消/排队超时判定为明确未写入（账本记 `DEFINITELY_FAILED`，清理 `PendingWriteJournal`）；其余一切情况维持 fail-closed，保留 `OUTCOME_UNKNOWN` 与原幂等键恢复屏障。
   - 已派发场景区分读/写：
     - **已派发写入**：即使在远端执行期间撤销权限或命中本地超时竞争，只要当次调用收到合法回执且通过 schema 与业务一致性验证，必须保留提交事实，不得误丢弃；若确实超时未回执，保留原幂等键与恢复屏障，并在原键恢复前再次强制校验权限。
     - **已派发读取**：若远端返回前路线已退役或权限已撤销，`PhoneGateway` 扣留该响应并返回 `PERMISSION_DENIED` / `APP_UNAVAILABLE`（`dispatched=true, outcomeUnknown=false`），禁止过期或撤权后的读取结果成为任务证据。

---

## 三、确定性故障注入测试矩阵（11/11 PASS）

测试类：`android/phone-gateway/src/ipcHostTest/kotlin/com/paos/gateway/BinderQueuedRevocationHostTest.kt`（运行于 `-I android/transport-binder/ipc-host.gradle :android:phone-gateway:testDebugUnitTest --rerun`）。

| # | 测试用例 | 覆盖场景 | 验证的业务次数与状态断言 | 结果 |
| --- | --- | --- | --- | --- |
| 1 | `readRevokedWhileQueuedNeverDispatchesToBinder` | 读取请求排队期间撤权 | `PERMISSION_DENIED`, `dispatched=false, outcomeUnknown=false`, `readCalls == 2`（仅 2 个阻塞读，排队读 0 派发） | **PASS** |
| 2 | `writeRevokedWhileQueuedNeverWritesAndDoesNotMarkUnknown` | 写入请求排队期间撤权 | `DENIED_PERMISSION`, `outcomeUncertain=false`, 无恢复屏障, journal 清空, `writeCalls == 0`, `savedNotes.isEmpty()`, ledger=`DEFINITELY_FAILED` | **PASS** |
| 3 | `policyVetoDuringQueueWaitBlocksWriteWithoutMutatingStore` | 排队期间实时安全策略否决 | `DENIED_PERMISSION`, `outcomeUncertain=false`, `writeCalls == 0`, `savedNotes.isEmpty()`, 权限库未被误删, ledger=`DEFINITELY_FAILED` | **PASS** |
| 4 | `writeCancelledWhileQueuedNeverDispatchesAndClearsBarrier` | 写入等待 IPC 工作者期间取消 | 抛出 `CancellationException`，释放阻塞后 `writeCalls == 0`, `savedNotes.isEmpty()`, 无恢复屏障, journal 清空, ledger=`DEFINITELY_FAILED(CANCELLED_BEFORE_DISPATCH)` | **PASS** |
| 5 | `writeTimedOutWhileQueuedNeverDispatchesAndClearsBarrier` | 写入等待 IPC 工作者期间超时（未派发） | `DENIED_UNAVAILABLE(EXECUTION_TIMEOUT)`, `outcomeUncertain=false`, `writeCalls == 0`, `savedNotes.isEmpty()`, journal 清空, ledger=`DEFINITELY_FAILED` | **PASS** |
| 6 | `writeRevokedDuringPackageIdentityVerificationNeverDispatches` | `PackageIdentityVerifier` 身份核验期间撤权 | `DENIED_PERMISSION`, `outcomeUncertain=false`, `writeCalls == 0`, `savedNotes.isEmpty()`, ledger=`DEFINITELY_FAILED` | **PASS** |
| 7 | `revocationAfterDispatchPreservesCommittedWriteReceiptAndWithholdsRead` | 派发后撤权（写保回执 / 读扣结果 / 后续请求即拒） | 已派发写返回 `SUCCESS`、`writeCalls == 1`、`savedNotes == [note-1]`、ledger=`CONFIRMED_SUCCESS`；随后第二次写被拒；已派发读返回 `PERMISSION_DENIED(dispatched=true, outcomeUnknown=false)` | **PASS** |
| 8 | `timeoutAfterDispatchAndRevocationBeforeSameKeyRecoveryPreserveBarrier` | 派发后超时 + 原键恢复前撤权 + 重授后原键幂等回放 | 超时返回 `TIMEOUT_OUTCOME_UNKNOWN` 并保留屏障与原 key；撤权后 `retryUnresolvedWrite` 返 `DENIED_PERMISSION` 且屏障不丢、`writeCalls == 1`；重授后原键重试返 `REPLAYED`、`writeCalls == 1`、`savedNotes == [note-1]`（零重复创建）、ledger=`CONFIRMED_SUCCESS` | **PASS** |
| 9 | `revokeThenRegrantWhileQueuedRejectsStaleRequestAndAllowsFreshRequest` | 排队期间撤权后立即重授 | 旧排队写被 `revocationEpoch` 拒绝（`PERMISSION_DENIED, dispatched=false, writeCalls == 0`）；重授后新请求成功写入 `note-1`（`writeCalls == 1`） | **PASS** |
| 10 | `simultaneousRevocationAndGenerationRetirementWhileQueuedNeverDispatches` | 撤权与 `onBindingDied` 连接代际失效同时发生 | 返回 `PERMISSION_DENIED` 或 `APP_UNAVAILABLE` 且 `dispatched=false, outcomeUnknown=false`, `writeCalls == 0`, `savedNotes.isEmpty()` | **PASS** |
| 11 | `normalAuthorizedQueuedRequestsSucceedCleanly` | 正常已授权排队写请求不受影响 | 返回 `SUCCESS`, `outcomeUncertain=false`, `writeCalls == 1`, `savedNotes == [note-1]`, ledger=`CONFIRMED_SUCCESS` | **PASS** |

补充关联回归全部通过：
- `SharedPrefsPermissionStoreTest`（`2/2 PASS`）：额外验证持久化 `commit()` 失败时既不更改内存权限也不递增 `revocationEpoch`。
- `IpcIdentityHostTest`（`10/10 PASS`）：身份/签名/UID/版本变更与热路径计数无退化（`PAOS_PM calls=20 signed=80 version=0 services=20 active=1`）。
- `WriteReceiptRecoveryTest`（全量通过）：覆盖超时竞争保留当次合法写回执、迟到读拒绝、账本持久化失败阻断恢复及跨 APP 部分完成保留。
- `IpcContentionTest`（`4/4 PASS`）：`PAOS_IPC_STALL blocked=2 permits=2 healthy=20/20`、`PAOS_IPC_IDLE cycles=50 permits=4 before=4 waitedMs=0 after=4`。
