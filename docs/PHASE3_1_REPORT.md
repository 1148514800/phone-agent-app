# PAOS Phase 3.1 (`v0.4.1`) Security Closure Acceptance & Verification Report

## 1. Executive Summary

- **Base Commit**: `a681a24e5ff76f2bf1c76faee2178983e09a642f` (Phase 3 `v0.4.0`)
- **Version**: `v0.4.1` (`android/phone-agent` `versionCode = 6`, `versionName = "0.4.1"`)
- **Objective**: Close all remote authorization lifecycle, execution-vs-egress status separation, cross-process trust/permission persistence, remote idempotency/protocol validation, and network runtime boundary gaps before opening Phase 4 Harness integration — while preserving existing AAP v0.1, mTLS, Desktop Gateway, Mac CLI, `SecureToolExecutor`, Notes, Todo, and `$PAOS_ENV_ROOT` isolation without architectural rewrites.
- **Automated Verification Result**: **117 / 117 automated tests PASSED** (**83** JVM/unit/real-mTLS integration tests + **34** Android Emulator instrumentation/Binder/UI/real bidirectional Mac-emulator E2E passes; `0` failures, `0` errors, `0` skipped), including **100% regression of all 106 prior Phase 0–3 tests** plus **11 new Phase 3.1 security tests**.
- **Phase 3.1 Security Closure Gates (Sections 1–6)**: **ALL PASS**.
- **Real Cloud Model Gate (Criterion P)**: **PASS** (user-verified on `2026-12-02` against live Mac Desktop Gateway + interactive Android Emulator with a real cloud LLM for Scenario C).
- **Physical Device Gate (Criterion O)**: Remains **`BLOCKED`** pending a physical Android phone on Wi-Fi LAN (explicitly NOT conflated with emulator mTLS verification).
- **Phase 4 Readiness**: All critical remote security closure tests pass over real mTLS HTTPS; codebase is cleared to open Phase 4 Harness integration.

---

## 2. Implemented Security Closure Fixes (Sections 1–5)

### 2.1 Remote Authorization Lifecycle (Section 1)
- **Live Verification Inside `SecureToolExecutor`**: Added `RemoteAuthorizationVerifier` (`createLiveRemoteAuthorizationVerifier`) checked directly inside `SecureToolExecutor` at all 5 lifecycle stages: `PRE_APPROVAL`, `POST_APPROVAL`, `PRE_DISPATCH`, `PRE_RETRY`, and `PRE_EGRESS` (no longer only at `DeviceRpcHandler` entry).
- **Targeted Undispatched Cancellation**: `SecureToolExecutor` runs each remote approval wait in a dedicated child coroutine (`PendingRemoteWaitHandle`). Revoking a device (`DeviceTrustStore.addRevocationListener`), revoking a tool permission (`DevicePermissionStore.addToolRevocationListener`), or stopping the server (`HttpsDeviceServer.onServerStopping`) immediately cancels ONLY matching pending undispatched remote approvals — returning deterministic `DEVICE_NOT_PAIRED` / `DEVICE_PERMISSION_DENIED` / `SERVER_STOPPED` (`outcomeUnknown = false`), committing zero writes, leaving `PendingWriteJournal` clean, and never disturbing local agent/debug executions or other devices.
- **Disconnect / Expiry Zero-Late-Dispatch**: `HttpsDeviceServer` runs an active TCP EOF/IO monitor (`150 ms` `soTimeout` loop) while awaiting `rpcDeferred` and checks `isRequestAlive()` before/after approval and before dispatch. Client disconnect, approval timeout, or server shutdown NEVER late-executes an undispatched write, clearly distinguishing pre-dispatch cancel (`CLIENT_DISCONNECTED` / `USER_APPROVAL_EXPIRED`, clean journal) from post-dispatch `OUTCOME_UNKNOWN`.

### 2.2 Separation of Execution Status vs. Data Egress Status (Section 2)
- **Protocol Model (`DeviceToolCallResult`)**: Added `executionSucceeded: Boolean`, `egressStatus: EgressStatus` (`ALLOWED`, `DENIED`, `NOT_APPLICABLE`), and `egressMessage: String?`.
- **Zero False Write Failure & Zero Data Leak**: In `SecureDeviceRpcBackend`, when a write tool succeeds (`SUCCESS` or `REPLAYED`) and Layer 3 cross-device return-data egress is denied (or times out), the response returns `Success(status = "SUCCESS"/"REPLAYED", executionSucceeded = true, egressStatus = DENIED, output = null, egressMessage = ...)` — never converting a committed write into a failure and never leaking unauthorized fields.
- **Client & Runtime Handling**:
  - **Mac CLI (`desktop-cli`)**: Exits `0` and prints a clear notice (`Operation succeeded on remote device (...), but return data was not authorized for cross-device egress (...). Do NOT repeat this write.`).
  - **`CompositeDeviceToolExecutor` + `AgentRuntime`**: Propagates `remoteEgressDenied = true` into `AgentToolCallResult` and feeds structured `SUCCESS_EGRESS_DENIED` (`executionSucceeded: true`) to the model with explicit instructions NOT to repeat the write.

### 2.3 Cross-Process Atomic Trust & Permission Storage (Section 3)
- **Cross-Process + Intra-JVM Locking (`AtomicLockedFile`)**: Combines canonical-path `ReentrantLock` + OS `FileChannel.lock()` + `0600` temp file + `fsync` (`FileChannel.force(true)`) + `StandardCopyOption.ATOMIC_MOVE`, eliminating Mac CLI vs. Desktop Gateway read-modify-write races.
- **Ephemeral Telemetry Separation**: Runtime online/offline status (`DeviceConnectionTelemetry`) is kept strictly in memory (`DeviceTrustStore.telemetry` `StateFlow`); `recordConnectionStatus(...)` NEVER writes to `trusted-devices.json`, making it impossible for status updates to resurrect a revoked device.
- **Full Cryptographic & Definition Binding**: `DevicePermissionStore` (`BoundToolGrant`, `BoundEgressGrant`) binds grants to full 64-hex `peerCertSha256`, `targetAppScopeKey`, and `toolDefinitionHash` (`ToolDefinitionDigest.compute(...)`). Wired across Mac CLI `devices grant`, Android `DevicesScreen`, and `SecureDeviceRpcBackend`.
- **Fail-Closed Default-Deny**: Persistence failures abort mutations (`IOException` in `FileDeviceTrustStore` / `FileDevicePermissionStore` / `SharedPrefsDeviceTrustStore` / `SharedPrefsDevicePermissionStore` using synchronous `editor.commit()`); corrupt files fail closed to empty trust / zero permissions.

### 2.4 Remote Idempotency & Strict Protocol Validation (Section 4)
- **Mandatory Valid `operationId` & Collision-Free Keys**: All remote writes must supply a valid `operationId` matching `^[A-Za-z0-9._:/-]{1,128}$`. `SecureToolExecutor` derives 192-bit SHA-256 keys (`r2-<48 hex>`) over full `deviceId` + full `certSha256` + `targetTrustRef.grantScopeKey` + `aapToolName` + full un-truncated `operationId`, eliminating truncation collisions.
- **Privacy-Safe Persistent `RemoteOperationLedger`**: Implemented `FileRemoteOperationLedger` (`$PAOS_ENV_ROOT/desktop/pairing/remote-op-ledger.json`, `AtomicLockedFile`) and `SharedPrefsRemoteOperationLedger` (synchronous `commit()`). Persists ONLY SHA-256 hashes and identity/tool-definition bindings — **zero plaintext private arguments**.
- **Safe Replay Guards**: Automatic replay requires live peer trust + matching full cert + matching `toolDefinitionHash` + confirmed target app business idempotency record (`AgentToolExecutor.checkIdempotencyRecordPresence(...)`). Unpaired peers (`DEVICE_NOT_PAIRED`), tool definition drift (`TOOL_DEFINITION_CHANGED`), cleared target app data (`MISSING -> MANUAL_VERIFICATION_REQUIRED`), or unconfirmable post-restart records (`UNKNOWN -> MANUAL_VERIFICATION_REQUIRED`) block automatic replay with zero duplicate writes.
- **CLI `ToolDescriptor.sideEffect` & Strict Client Validation**:
  - Mac CLI `call` fetches trusted `ToolDescriptor` via `device/tools/list` first, determines read vs. write strictly from `descriptor.sideEffect != SideEffect.READ_ONLY` (removing tool-name suffix guessing), and passes `descriptor.outputSchema` to `HttpsDeviceClient`.
  - `HttpsDeviceClient` strictly validates BOTH success and error responses: JSON-RPC `id` match, `error.code <-> error.data.errorType` consistency, `protocolVersion`, `deviceId`, `appId`, `toolName`, `status`, `egressStatus`/`output` invariant, and `JsonSchemaValidator` `outputSchema` checks — conservatively marking post-send untrusted responses on writes as `OUTCOME_UNKNOWN`.

### 2.5 Network Runtime Boundaries (Section 5)
- **Bounded Time Budgets**: Approval (`60 s`), cross-device egress prompt (`30 s`), tool execution (`10 s`, clamped `500..30,000 ms`), per-peer discovery (`2 s`), and concurrent total remote discovery budget (`2.5 s`) in `CompositeDeviceToolExecutor` so offline/hanging peers never stall local Notes/Todo tool discovery.
- **Explicit Android Foreground Network Service Lifecycle**: Added `PhoneNetworkForegroundService` (`android:exported="false"`, `foregroundServiceType="dataSync"`, `START_NOT_STICKY`) with persistent status notification + Stop action, cleanly stopping `PhoneNetworkServer` and cancelling all pending undispatched remote approvals on explicit stop, `onTaskRemoved`, or `onDestroy`.

---

## 3. Executed Commands & Built Artifacts

### 3.1 Actual Verification Commands Executed
```bash
./scripts/doctor.sh
./scripts/build.sh
./scripts/test.sh --jvm-only
./scripts/e2e-verify.sh
```

### 3.2 Built Artifacts Verified
- `android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk` (`v0.4.1`, `versionCode=6`, `16M`)
- `android/apps/notes/build/outputs/apk/debug/notes-debug.apk` (`17M`, zero `INTERNET`)
- `android/apps/todo/build/outputs/apk/debug/todo-debug.apk` (`17M`, zero `INTERNET`)
- `desktop-cli/build/install/desktop-cli/bin/desktop-cli`
- `android/apps/untrusted-caller/build/outputs/apk/debug/untrusted-caller-debug.apk` (`3.3M`)

---

## 4. Mandatory Phase 3.1 Real Test Coverage Matrix (Section 6)

All network security scenarios execute over **real loopback mTLS HTTPS sockets** (`HttpsDeviceServer` / `SSLServerSocket` + `HttpsDeviceClient` / `SSLSocket` with pinned EC P-256 X.509 certificates).

| # | Section 6 Requirement | Test Method(s) & Transport | Result |
| --- | --- | --- | --- |
| **1** | Unpair device while remote write waits for approval -> zero write (+ local unaffected) | `Phase31SecurityClosureMtlsTest#unpairing device while remote write waits for approval cancels request with zero writes and leaves local writes unaffected` (**Real mTLS HTTPS**) | **PASS** |
| **2** | Revoke tool permission while waiting for approval -> zero write (+ local unaffected) | `Phase31SecurityClosureMtlsTest#revoking tool permission while remote write waits for approval cancels request with zero writes and leaves local writes unaffected` (**Real mTLS HTTPS**) | **PASS** |
| **3** | Client disconnects during approval, then stale prompt approved -> zero write | `Phase31SecurityClosureMtlsTest#client disconnect during approval prevents stale approval from committing write` (**Real raw mTLS `SSLSocket`**) | **PASS** |
| **4** | Write succeeds, return data egress denied -> client & runtime recognize success (no duplicate write) | `Phase31SecurityClosureMtlsTest#committed write with denied cross-device egress returns executionSucceeded true egressStatus DENIED null output and stops duplicate write in AgentRuntime` + `DesktopCliTest#CLI infers write mode strictly from ToolDescriptor sideEffect and surfaces committed write with denied egress cleanly` (**Real mTLS HTTPS**) | **PASS** |
| **5** | Mac CLI revokes device concurrently while Gateway updates online status -> device never resurrects | `NetworkCoreTest#concurrent CLI revoke and Gateway online status updates never resurrect revoked device` + `NetworkCoreTest#permission bindings enforce full cert scope and tool digest and stores fail closed on corrupt or unwritable files` | **PASS** |
| **6** | Distinct long `operationId`s do not produce identical business idempotency keys | `Phase31SecurityClosureMtlsTest#distinct long operationIds sharing a 64-char prefix produce distinct business idempotency keys and missing opId is rejected` (**Real mTLS HTTPS**) | **PASS** |
| **7** | Safe replay after Gateway restart, tool definition change, cleared app data, and unpair | `Phase31SecurityClosureMtlsTest#safe replay verification across gateway restart tool definition change cleared app data and unpaired peer` (**Real mTLS HTTPS + persistent `AtomicLockedFile` ledger**) | **PASS** |
| **8** | Error response ID mismatch, error code mismatch, tool/app identity mismatch & `outputSchema` failure | `Phase31SecurityClosureMtlsTest#strict client validation rejects mismatched error response ID inconsistent error code wrong tool identity and outputSchema violation` (**Real mTLS `SSLServerSocket`**) | **PASS** |
| **9** | Bounded discovery budget for offline/hanging peer | `Phase31SecurityClosureMtlsTest#offline or hanging remote peer respects bounded discovery budget without blocking local tools` (**Real TCP/TLS socket**) | **PASS** |
| **10** | Regression of all 106 prior Phase 0–3 automated tests | `./scripts/test.sh --jvm-only` (`72` prior JVM/mTLS/unit tests) + `./scripts/e2e-verify.sh` (`34` Android Emulator E2E tests + Logcat zero-leak check) | **PASS** |

---

## 5. Full Verified Automated Test Inventory (117 / 117 PASS)

### 5.1 JVM, Unit & Real mTLS Integration Tests (83 / 83 PASS)

| Test Class | Tests | Failures | Status |
| --- | ---: | ---: | --- |
| `com.paos.protocol.ProtocolCoreTests` | 7 | 0 | PASS |
| `com.paos.agent.core.AgentRuntimeTest` | 16 | 0 | PASS |
| `com.paos.agent.core.SecureToolExecutorTest` | 9 | 0 | PASS |
| `com.paos.model.openai.OpenAiCompatibleModelProviderTest` | 9 | 0 | PASS |
| `com.paos.network.NetworkCoreTest` | 7 | 0 | PASS |
| `com.paos.transport.https.MutualTlsHttpsIntegrationTest` | 8 | 0 | PASS |
| `com.paos.transport.https.Phase31SecurityClosureMtlsTest` | 8 | 0 | PASS |
| `com.paos.desktop.gateway.DesktopGatewayTest` | 1 | 0 | PASS |
| `com.paos.desktop.cli.DesktopCliTest` | 2 | 0 | PASS |
| `com.paos.gateway.PhoneGatewayTest` | 6 | 0 | PASS |
| `com.paos.transport.binder.BoundedIpcExecutorTest` | 4 | 0 | PASS |
| `com.paos.transport.binder.BinderConstantsTest` | 1 | 0 | PASS |
| `com.paos.sdk.AgentAppRegistryTest` | 1 | 0 | PASS |
| `com.paos.notes.NotesMetadataTest` | 1 | 0 | PASS |
| `com.paos.todo.TodoUnitTests` | 2 | 0 | PASS |
| `com.paos.phoneagent.PhoneAgentUnitTest` | 1 | 0 | PASS |
| **Total JVM / Unit / Real mTLS** | **83** | **0** | **PASS** |

### 5.2 Android Emulator Instrumentation & Bidirectional Mac <-> Emulator E2E (34 / 34 PASS)

Fresh log evidence: `.dev-env/logs/e2e-verify-20261202-191330.log`

| Test Class | Tests | Status |
| --- | ---: | --- |
| `com.paos.notes.NotesRoomTransactionTest` | 1 | PASS |
| `com.paos.phoneagent.PhoneAgentE2eBinderTest` | 3 | PASS |
| `com.paos.notes.NotesUiComposeTest` | 1 | PASS |
| `com.paos.phoneagent.PhoneAgentUiAndPersistenceTest` | 3 | PASS |
| `com.paos.phoneagent.PhoneAgentLifecycleE2eTest` | 8 | PASS |
| `com.paos.test.fixtures.SameSignedCallerSecurityTest` | 1 | PASS |
| `com.paos.untrusted.caller.UntrustedCallerSecurityTest` | 2 | PASS |
| `com.paos.phoneagent.Phase2PreHardeningRestartTest` | 2 | PASS |
| `com.paos.phoneagent.Phase1AgentE2eUiTest` | 4 | PASS |
| `com.paos.todo.TodoRoomAndToolsTest` | 2 | PASS |
| `com.paos.todo.TodoUiComposeTest` | 1 | PASS |
| `com.paos.phoneagent.Phase2MultiAppE2eTest` | 3 | PASS |
| `com.paos.phoneagent.Phase3CrossDeviceE2eTest` | 3 | PASS |
| **Total Android Emulator E2E** | **34** | **PASS** |

- **Live Mac CLI Scenario A Verification**: `apps list`, `tools list`, approved `todo.create` (sideEffect-inferred `WRITE`, `executionSucceeded: true`, `egressStatus: "ALLOWED"`), same-key `replayed: true` retry, mutated-args `IDEMPOTENCY_CONFLICT`, Todo Compose UI dump confirming `Mac_CLI_Created_Todo`, and immediate post-revoke mTLS rejection all **PASS**.
- **Logcat Privacy Audit**: **PASS** — zero private note/todo bodies, API keys, or private keys found in `adb logcat -d`.

---

## 6. Known Limitations & Acceptance Status

1. **Criterion O (Physical Android Phone Wi-Fi LAN) — `BLOCKED`**:
   - No physical Android handset was connected during this verification run. Automated bidirectional E2E runs over real mTLS HTTPS between the isolated Android API 35 Emulator and real macOS Desktop Gateway/CLI (`10.0.2.2` / `adb forward`). Physical phone Wi-Fi LAN validation remains explicitly `BLOCKED` until executed on real hardware following [`docs/DEVICE_PAIRING.md`](DEVICE_PAIRING.md) Section 3.
2. **Post-Restart Automatic Replay for Android Binder Apps**:
   - Because AAP v0.1 currently exposes no read-only idempotency-record probe method over Binder, `GatewayAgentToolExecutor.checkIdempotencyRecordPresence(...)` conservatively returns `UNKNOWN`. After a Phone Gateway process restart, automatic same-key remote replay refuses blind re-execution with `MANUAL_VERIFICATION_REQUIRED` rather than risking duplicate writes after app data clears. A future AAP v0.2 metadata probe can upgrade this safely when needed.
3. **Mac Private Key Storage**:
   - Mac Desktop Gateway stores its EC P-256 PKCS#12 keystore + random 256-bit passphrase under `$PAOS_ENV_ROOT/desktop/identity/` with `0600` POSIX permissions (isolated by macOS user-account boundary; Keychain/Secure Enclave migration remains a Phase 4+ enhancement).
4. **Phase 4 Entry Status**:
   - All Phase 3.1 critical remote security closure requirements and real mTLS tests (**117 / 117**) have **PASSED**. The system is cleared to proceed to Phase 4 Harness integration while keeping Criterion O tracked separately until physical Android hardware testing is completed.
