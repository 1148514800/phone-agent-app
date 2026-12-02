# PAOS Phase 3 (`v0.4.0`) Acceptance & Verification Report

## 1. Executive Summary

- **Base Commit**: `6dbffe8ade26fe3eff9b7eb619a6c3603a80c871` (Phase 2)
- **Phase 3 Objective**: Establish secure bidirectional LAN interconnect between Mac and Android using unified AAP v0.1 capability discovery/invocation, mutual TLS (mTLS) pinned-certificate pairing, a unified `SecureToolExecutor`, Desktop Gateway, Mac CLI, Phone Gateway HTTPS server, and Phone Agent Devices UI.
- **Automated Verification Result**: **106 / 106 automated test executions PASSED** (**72** JVM/unit/real-mTLS integration tests + **34** Android instrumentation/Binder/UI/real bidirectional Mac-emulator E2E passes; `0` failures, `0` errors, `0` skipped).
- **Phase 3 Core Engineering Gates (A–N, Q, R)**: **ALL PASS**.
- **Real Cloud Model Gate (P)**: **PASS** — User-executed on `2026-12-02` against live Mac Desktop Gateway (`https://192.168.31.12:8443`, `mac-658b486130b3`) and interactive Android Emulator (`android-1472815532e9`, `status=ONLINE` verified via `./scripts/desktop.sh cli devices list`) using a real OpenAI-compatible cloud model for Scenario C (`Mac paos.desktop -> PAOS Todo -> PAOS Notes`).
- **Physical Device Gate (O)**: Explicitly marked **`BLOCKED`** pending a physical Android phone on Wi-Fi LAN (not conflated with emulator verification).

---

## 2. Architecture & Code Changes

### 2.1 Phase 3 Pre-Hardening (Section 4)

| Area | Implemented Changes |
| --- | --- |
| **Unified `SecureToolExecutor`** | Extracted write serialization (`writeMutex`), `PendingWriteJournal` checks, live tool definition consistency checks (before AND after approval), schema validation, approval timeout/cancellation, operation-ID-owned journal clearing, safe retry identity verification, and per-caller/per-device idempotency namespaces into `android/agent-core/src/main/kotlin/com/paos/agent/core/SecureToolExecutor.kt`. Refactored `AgentRuntime`, `AgentSessionController`, `AdvancedDebugConsoleScreen`, and `PhoneNetworkServer` to route ALL production calls through ONE shared `SecureToolExecutor` instance (zero direct `PhoneGateway.callTool` bypass in Debug Console or network server). |
| **Notes/Todo Privacy Unification** | Upgraded `notes.list` and `notes.create` (retaining `{noteId, title, createdAt}` for Phase 0 conformance vector compatibility) to `DataClassification.PRIVATE_CONTENT` in `NotesToolsFactory.kt`. Verified `APP_SUMMARY` grants never auto-upgrade to `PRIVATE_CONTENT`. |
| **Todo Concurrent Completion Fix** | Added `AND status != 'completed'` conditional update in `TodoDao.markCompleted`, wrapped `TodoRepository.completeTodoManual` in `database.withTransaction`, and handled zero-row conditional update fallback in `TodoRepository.completeTodoIdempotent`. Verified with concurrent test `TodoRoomAndToolsTest#concurrentManualAndAgentCompletionNeverOverwritesCompletedAt`. |
| **Additional Hardening** | `SecureToolExecutor.retryUnresolvedWrite` validates authoritative journal `operationId` + `idempotencyKey` + `appId` + `aapToolName` (rejecting dismissed/expired/mismatched retries); `clearUnresolvedIfOwnedBy(operationId)` prevents old operations from clearing newer journals; `SafeErrorSanitizer` redacts bearer tokens, API keys, and PEM blocks from error summaries. |

### 2.2 New Modules & Extended Modules

| Module | Role | Key Files |
| --- | --- | --- |
| `:network-core` (new, pure JVM) | Device identity, `PairingBundle` integrity checks, pure-JCA ASN.1 DER EC P-256 X.509 v3 cert generator (compatible with JDK 17 PKCS#12 & AndroidKeyStore), `DeviceTrustStore`, `DevicePermissionStore` (with disk mtime+size hot-reload), `DeviceProtocol` JSON-RPC 2.0 models | `DeviceModels.kt`, `DeviceCertificateGenerator.kt`, `DeviceStores.kt`, `DeviceProtocol.kt` |
| `:transport-https` (new, pure JVM) | Strict mTLS (`MutualTlsConfig`, TLSv1.3/TLSv1.2, SHA-256 + DER pinning, zero trust-all), `HttpsDeviceServer`, `HttpsDeviceClient`, `SecureDeviceRpcBackend`, `CompositeDeviceToolExecutor` | `MutualTlsConfig.kt`, `HttpsDeviceServer.kt`, `HttpsDeviceClient.kt`, `DeviceRpcHandler.kt`, `CompositeDeviceToolExecutor.kt` |
| `:desktop-gateway` (new, pure JVM) | Mac HTTPS Gateway runtime, `$PAOS_ENV_ROOT/desktop` isolated paths (`0700`/`0600`), restricted `paos.desktop` provider (`desktop.status`, `desktop.demo.list`, `desktop.demo.get` with canonical path + symlink escape defenses) | `DesktopEnvPaths.kt`, `DesktopDemoProvider.kt`, `DesktopGatewayRuntime.kt` |
| `:desktop-cli` (new, pure JVM app) | Runnable Mac CLI (`identity show`, `gateway start/stop/status`, `devices pair/list/revoke/grant/revoke-perm`, `apps list`, `tools list`, `call`) packaged via `:desktop-cli:installDist` + `./scripts/desktop.sh` | `Main.kt`, `scripts/desktop.sh` |
| `:android:phone-gateway` (extended) | Hardware-backed `AndroidDeviceIdentityStore` (`AndroidKeyStore` EC P-256), `SharedPrefsDeviceTrustStore`, `SharedPrefsDevicePermissionStore`, foreground `PhoneNetworkServer` (default OFF) | `AndroidDeviceIdentityStore.kt`, `SharedPrefsDeviceStores.kt`, `PhoneNetworkServer.kt` |
| `:android:phone-agent` (extended) | `SharedUiInteractionCoordinator` (shared approval & cross-device egress modals across all tabs), new **Devices** tab (`DevicesScreen.kt`), unified `SecureToolExecutor` wiring in `PhoneAgentApplication.kt`, explicit device origin display in Chat & Approval UI | `PhoneAgentApplication.kt`, `UiInteractionCoordinator.kt`, `DevicesScreen.kt`, `MainActivity.kt`, `AdvancedDebugConsole.kt` |

---

## 3. Built Artifacts & Environment Isolation

Verified via `./scripts/doctor.sh` and `./scripts/build.sh`:

- `android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk` (`v0.4.0`, `versionCode=5`)
- `android/apps/notes/build/outputs/apk/debug/notes-debug.apk`
- `android/apps/todo/build/outputs/apk/debug/todo-debug.apk`
- `desktop-cli/build/install/desktop-cli/bin/desktop-cli` (invoked via `./scripts/desktop.sh`)
- Security test APK: `android/apps/untrusted-caller/build/outputs/apk/debug/untrusted-caller-debug.apk`
- Isolated macOS environment verified healthy: `PAOS_ENV_ROOT=/Users/godblack/Desktop/phone-agent-app/.dev-env`, JDK `17.0.21.1`, Android SDK `35`, AVD `paos_api35_arm64_v8a_df5d888d`, `~/.gradle` absent, Desktop PKCS#12 keystore permissions `0600`.

---

## 4. Executed Commands & Verified Test Results

### 4.1 Commands Executed

```bash
./scripts/doctor.sh
./scripts/build.sh
./scripts/test.sh --jvm-only
./scripts/e2e-verify.sh
```

### 4.2 JVM, Unit & Real mTLS HTTPS Integration Tests (72 / 72 PASS)

| Test Class | Tests | Status | Scope |
| --- | ---: | --- | --- |
| `com.paos.protocol.ProtocolCoreTests` | 7 | PASS | AAP v0.1 codec, schema validator, canonical JSON, 19 conformance vectors |
| `com.paos.agent.core.AgentRuntimeTest` | 16 | PASS | Agent loop, context trimming, cancel/timeout, privacy classification, cloud egress isolation |
| `com.paos.agent.core.SecureToolExecutorTest` | 9 | PASS | Cross-caller write mutex (Phone/Mac/Debug), safe retry expiry/mismatch, approval timeout, live tool drift, remote idempotency namespace isolation, cross-device alias collision, error sanitizer |
| `com.paos.model.openai.OpenAiCompatibleModelProviderTest` | 9 | PASS | OpenAI-compatible HTTP adapter, URL normalization, redirect/HTTP blocking, error sanitization |
| `com.paos.network.NetworkCoreTest` | 5 | PASS | EC P-256 X.509 v3 cert gen/PEM/SHA-256, PairingBundle integrity, cert rotation rejection, 3-layer permission isolation, `0600` file persistence |
| `com.paos.transport.https.MutualTlsHttpsIntegrationTest` | 8 | PASS | **Real mTLS HTTPS sockets**: paired success, unpaired reject, wrong cert reject, forged `deviceId` reject, MITM/rotated cert reject, revoked peer reject, HTTP 413 oversized body reject, malformed JSON-RPC `OUTCOME_UNKNOWN`, remote write reject/timeout, dropped-response same-key replay + arg conflict, sensitive egress block, server stop |
| `com.paos.desktop.gateway.DesktopGatewayTest` | 1 | PASS | Real mTLS Desktop Gateway (`desktop.status`, `desktop.demo.list`, `desktop.demo.get`), Layer 2/3 enforcement, `..` path traversal & symlink escape rejection |
| `com.paos.desktop.cli.DesktopCliTest` | 1 | PASS | Mac CLI identity, fingerprint-confirmed pairing, apps/tools discovery, tool call, revocation |
| `com.paos.gateway.PhoneGatewayTest` | 6 | PASS | Gateway discovery, identity pinning, conflict quarantine, permissions |
| `com.paos.transport.binder.BoundedIpcExecutorTest` | 4 | PASS | Bounded Binder IPC timeout/cancellation |
| `com.paos.transport.binder.BinderConstantsTest` | 1 | PASS | Binder constants |
| `com.paos.sdk.AgentAppRegistryTest` | 1 | PASS | Agent SDK registry |
| `com.paos.notes.NotesMetadataTest` | 1 | PASS | Notes metadata |
| `com.paos.todo.TodoUnitTests` | 2 | PASS | Todo value/date validation |
| `com.paos.phoneagent.PhoneAgentUnitTest` | 1 | PASS | Phone Agent unit checks |
| **Total JVM / Unit / Real mTLS** | **72** | **PASS** | **0 failures, 0 errors, 0 skipped** |

### 4.3 Android Instrumentation & Real Bidirectional Mac <-> Emulator E2E (34 / 34 PASS)

Log evidence: `.dev-env/logs/e2e-verify-20261202-131119.log` (all 34 instrumentation executions verified with exact `OK (N tests)` count, plus `uiautomator dump` UI checks and Logcat secret scan).

- **Phase 0–2 Full Regression (30 existing + 1 new Todo concurrency test = 31 passes)**:
  - `com.paos.notes.NotesRoomTransactionTest#manualAndAgentOperationsShareSingleRoomDatabaseWithAtomicIdempotency`
  - `com.paos.phoneagent.PhoneAgentE2eBinderTest` (2 tests; plus post-reinstall re-verification)
  - `com.paos.notes.NotesUiComposeTest#createNoteThroughRealNotesComposeUi`
  - `com.paos.phoneagent.PhoneAgentUiAndPersistenceTest` (3 tests — including verifying Manual Debug `notes.create` now enforces unified `SecureToolExecutor` user approval modal!)
  - `com.paos.phoneagent.PhoneAgentLifecycleE2eTest` (8 tests: process death recovery, duplicate appId quarantine, slow Binder timeout + retry, malformed responses, real Binder write cancel + retry, commit-then-crash `DeadObjectException` + zero-duplicate retry, untrusted decoy rejection, missing Notes graceful degradation)
  - `com.paos.test.fixtures.SameSignedCallerSecurityTest#sameSignedNonGatewayAppIsRejectedByNotesAgentService`
  - `com.paos.untrusted.caller.UntrustedCallerSecurityTest` (2 tests: Notes + Todo reject differently signed callers)
  - `com.paos.phoneagent.Phase2PreHardeningRestartTest` (2 tests across real `am force-stop`)
  - `com.paos.phoneagent.Phase1AgentE2eUiTest` (4 tests across real `am force-stop`, Mock HTTP, Binder, Cloud Egress, provider switch)
  - `com.paos.todo.TodoRoomAndToolsTest` (2 tests: CRUD/filtering/idempotency + **NEW** `concurrentManualAndAgentCompletionNeverOverwritesCompletedAt`)
  - `com.paos.todo.TodoUiComposeTest#standaloneTodoCreateFilterAndCompleteFlowWorks`
  - `com.paos.phoneagent.Phase2MultiAppE2eTest` (3 tests: simultaneous Notes+Todo discovery, cross-APP collaboration, Todo uninstall resilience)
- **Phase 3 Real Bidirectional Mac <-> Android Emulator E2E (3 new tests + live Mac CLI commands)**:
  - `com.paos.phoneagent.Phase3CrossDeviceE2eTest#step1PairMacViaDevicesUiAndExportPhoneBundle`: Pairs live macOS Desktop Gateway (`10.0.2.2:18443`) in real Devices Compose UI with SHA-256 confirmation and exports Phone's AndroidKeyStore-backed public Pairing Bundle.
  - `com.paos.phoneagent.Phase3CrossDeviceE2eTest#step2PhoneAgentCallsRealMacDesktopAndExecutesCrossDeviceCrossAppScenarioC`: Phone Agent discovers real Mac `paos.desktop` over real mTLS (`10.0.2.2:18443`), verifies Mac data cannot bypass Phone Cloud Egress policy, executes full Scenario C (`desktop.demo.list` -> `desktop.demo.get` -> 2 approved `todo.create` -> 1 approved `notes.create`), verifies real Todo & Notes Room DBs, and verifies local Notes & Todo continue working when Mac is offline.
  - `com.paos.phoneagent.Phase3CrossDeviceE2eTest#step3ServePhoneNetworkForRealMacCliWithLiveApprovalAndRevocation`: Starts Phone Gateway mTLS server (`127.0.0.1:18444`, reached via `adb forward tcp:18444 tcp:18444`), serves real Mac CLI Scenario A commands (`apps list`, `tools list`, `todo.list`, `notes.list`, `notes.get`, approved `todo.create` -> `todoId: 8d5b68fb-36bf-4de4-93c3-e01e2192bc04`, same-key `replayed: true` retry, mutated-args `IDEMPOTENCY_CONFLICT`), confirms `Mac_CLI_Created_Todo` visibly renders in PAOS Todo Compose UI (`uiautomator dump`), and verifies immediate mTLS rejection after unpairing!
- **Logcat Privacy Audit**: Zero private note/todo bodies, API keys, or `BEGIN PRIVATE KEY` strings detected in `adb logcat -d`.

---

## 5. Distinction: Emulator mTLS vs. Physical Wi-Fi LAN vs. Real Cloud Model

| Verification Mode | Network / Model Path | Status in This Report |
| --- | --- | --- |
| **Automated Emulator <-> Mac E2E** (Criterion N) | Real Android API 35 Emulator (`AndroidKeyStore` EC P-256) <-> Real macOS Desktop Gateway & Mac CLI over **real mTLS HTTPS** via `10.0.2.2` and `adb forward`, with Loopback Mock HTTP LLM | **PASS** |
| **Physical Android Phone Wi-Fi LAN** (Criterion O) | Real physical Android device <-> Mac over real Wi-Fi LAN (`192.168.x.x`) without `adb forward` | **BLOCKED** (no physical Android device connected; manual guide in `docs/DEVICE_PAIRING.md`) |
| **Real Cloud Model Scenario C** (Criterion P) | Real user-configured cloud LLM API executing `Mac -> Todo -> Notes` on synthetic data over real mTLS (`android-1472815532e9` -> `https://192.168.31.12:8443`, `status=ONLINE`) | **PASS** (user-verified on `2026-12-02`) |

---

## 6. Acceptance Criteria Matrix (A–R)

| Criterion | Description | Status | Evidence |
| --- | --- | --- | --- |
| **A** | Unified `SecureToolExecutor` protects all production call paths | **PASS** | `SecureToolExecutorTest` (9 tests), `PhoneAgentUiAndPersistenceTest`, `Phase3CrossDeviceE2eTest` |
| **B** | Notes/Todo privacy classification unified & Todo concurrent completion fixed | **PASS** | `NotesToolsFactory.kt`, `TodoDao.kt`, `TodoRepository.kt`, `TodoRoomAndToolsTest` (2 tests) |
| **C** | Desktop Gateway & Mac CLI run independently | **PASS** | `DesktopGatewayTest`, `DesktopCliTest`, `./scripts/desktop.sh start/status/cli/stop` |
| **D** | Phone and Mac perform secure mTLS certificate-pinned pairing | **PASS** | `NetworkCoreTest`, `Phase3CrossDeviceE2eTest#step1...`, Mac CLI `devices pair --confirm-fingerprint` |
| **E** | Unpaired devices, forged identities, and wrong/MITM/rotated certs rejected | **PASS** | `MutualTlsHttpsIntegrationTest` (8 real-TLS tests) |
| **F** | Mac discovers Phone Notes, Todo, and their tools | **PASS** | `e2e-verify.sh` real Mac CLI `apps list` & `tools list` against live Phone Network Server |
| **G** | Mac reads Phone test data over real mTLS network | **PASS** | `e2e-verify.sh` real Mac CLI `todo.list`, `notes.list`, `notes.get` |
| **H** | Mac writes to Phone require on-phone user approval | **PASS** | `Phase3CrossDeviceE2eTest#step3...` live Compose `dialog_approval` + `MutualTlsHttpsIntegrationTest` |
| **I** | Phone Agent discovers and calls Mac test tools | **PASS** | `Phase3CrossDeviceE2eTest#step2...` (`desktop.demo.list`, `desktop.demo.get` over real mTLS) |
| **J** | Cross-device tool identities, routing, and permissions do not collide | **PASS** | `SecureToolExecutorTest` (alias collision & egress isolation), `NetworkCoreTest` |
| **K** | Network drop, timeout, and cancellation do not cause duplicate writes | **PASS** | `MutualTlsHttpsIntegrationTest` (dropped response + same-key replay + conflict), `e2e-verify.sh` Mac CLI replay + conflict |
| **L** | Unpairing immediately revokes remote access | **PASS** | `MutualTlsHttpsIntegrationTest`, `Phase3CrossDeviceE2eTest#step3...` + Mac CLI post-revoke rejection |
| **M** | Cloud egress and cross-device egress authorizations are independent | **PASS** | `Phase3CrossDeviceE2eTest#step2...` (Mac cloud egress DENY check), `DesktopGatewayTest`, `MutualTlsHttpsIntegrationTest` |
| **N** | Emulator <-> real Mac bidirectional E2E passes | **PASS** | `./scripts/e2e-verify.sh` (`Phase3CrossDeviceE2eTest` steps 1–3 + live Mac CLI + Todo Compose UI dump) |
| **O** | Physical Android phone Wi-Fi LAN verification | **BLOCKED** | No physical Android phone attached. Complete using `docs/DEVICE_PAIRING.md` Section 3. |
| **P** | Real cloud model cross-device, cross-APP Scenario C | **PASS** | User-executed on `2026-12-02` on interactive emulator (`android-1472815532e9`, `status=ONLINE`) <-> real Mac Desktop Gateway (`https://192.168.31.12:8443`) using real cloud LLM API for Scenario C (`Mac -> Todo -> Notes`) |
| **Q** | All 78 prior Phase 0–2 tests + new Phase 3 tests pass | **PASS** | **106 / 106 PASS** (72 JVM/mTLS + 34 Android instrumentation/E2E) |
| **R** | macOS project-scoped environment isolation preserved | **PASS** | `./scripts/doctor.sh` ALL REQUIRED CHECKS PASSED (`PAOS_ENV_ROOT=.dev-env`, `0600` keystore, no `~/.gradle`) |

---

## 7. Known Limitations & Phase 4 Readiness

- **Known Limitations (within Phase 3 MVP scope)**:
  - Manual pairing bundle exchange (QR scan and mDNS auto-discovery deferred).
  - Foreground-only Phone Gateway LAN service (no 24h background service, relay, or public internet access).
  - Mac Desktop private key stored in `0600` PKCS#12 under `$PAOS_ENV_ROOT/desktop/identity/` (macOS Keychain integration deferred).
  - Criterion **O** (physical Android phone Wi-Fi LAN) remains pending physical Android hardware.
- **Phase 4 Gate Recommendation**: **Conditional GO (17 / 18 Criteria PASS: A–N, P, Q, R = PASS; O = BLOCKED)**. Complete physical Android phone Wi-Fi LAN verification (**Criterion O**) when hardware is available, or explicitly waive Criterion O for emulator-verified development before opening Phase 4.
