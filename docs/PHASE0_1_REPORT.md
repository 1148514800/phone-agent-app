# Personal Agent OS (PAOS) — Phase 0.1 (`v0.1.1`) Closure & Acceptance Report

Date: 2026-11-30  
Baseline Commit: `f35f171` (Phase 0)  
Host: macOS 27.2.1 (`arm64`, 16 GiB RAM, HVF `kern.hv_support = 1`)  
Test Target: Project-Dedicated Android 15 (API 35) ARM64 Emulator (`paos_api35_arm64_v8a_df5d888d`, verified via `emu avd name` + `emu avd path`)  
Overall Phase 0.1 Verdict: **PASS — 10 / 10 Supplementary Criteria & 12 / 12 Original Phase 0 Criteria Verified (`33 / 33` automated tests passed, `0 FAIL`, `0 BLOCKED`)**  
Phase 1 Gate Recommendation: **READY TO ENTER PHASE 1**

---

## 1. Rebuilt Official APK Artifacts

| Artifact | Application ID | Size | Certificate SHA-256 | Path |
|---|---|---|---|---|
| **Phone Agent APK** | `com.paos.phoneagent` | 16 MiB | `c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df` | `android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk` |
| **Notes APK** | `com.paos.notes` | 16 MiB | `c1bbd5adc45d17321b5ca479bc35b9e3997cfa6cf84aa176ac82c966c94ef7df` | `android/apps/notes/build/outputs/apk/debug/notes-debug.apk` |

Manifest permission verification (`aapt2 dump permissions`):
- `com.paos.phoneagent`: `com.paos.permission.BIND_AGENT_APP` (`signature`) + AndroidX internal `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`. Zero `QUERY_ALL_PACKAGES`, Accessibility, Root, or `INTERNET`.
- `com.paos.notes`: Zero dangerous/special permissions (only AndroidX internal `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`). Zero `QUERY_ALL_PACKAGES`, Accessibility, Root, or `INTERNET`.

---

## 2. Audit Remediation Mapping (P1 & P2)

| Priority & Area | Fix Summary | Modified / Added Files | Verifying Tests | Status |
|---|---|---|---|---|
| **P1: Binder Timeout & Lifecycle** | Replaced direct blocking `binder.execute` inside `withTimeout` with `BoundedIpcExecutor` (4-thread daemon pool + `Semaphore`) so synchronous Binder stalls return `EXECUTION_TIMEOUT` promptly while keeping active remote calls bounded; added `stateLock` + monotonic `currentGeneration` tokenizing bind/disconnect/rescan/late `ServiceConnection` callbacks; documented non-cancellation & same-idempotencyKey retry semantics. | `android/transport-binder/.../BoundedIpcExecutor.kt`, `android/transport-binder/.../BinderAapTransport.kt`, `android/apps/test-fixtures/.../SlowBinderFixtureService.kt` | `BoundedIpcExecutorTest` (2 JVM tests), `PhoneAgentLifecycleE2eTest#verifySlowBinderTimeoutAndIdempotentWriteRetry`, `PhoneAgentLifecycleE2eTest#verifyBinderProcessDeathRecoveryOnLiveConnection` | **PASS** |
| **P1: Permission Boundary** | Removed `PhoneGateway.sendRawToApp` (and its `overridePermissions` parameter) completely from production code; added test-only `BinderConformanceAdapter` in `androidTest`; added same-signed non-Gateway test APK (`com.paos.test.fixtures`); documented atomic call-initiation permission check & in-flight non-cancellation semantics. | `android/phone-gateway/.../PhoneGateway.kt`, `android/phone-agent/src/androidTest/.../BinderConformanceAdapter.kt`, `android/apps/test-fixtures/src/androidTest/.../SameSignedCallerSecurityTest.kt` | `SameSignedCallerSecurityTest`, `PhoneGatewayTest`, `PhoneAgentUiAndPersistenceTest` | **PASS** |
| **P1: App Identity Binding** | Added cross-device extensible `TrustedAppIdentity` (`deviceId\|transportKind\|principalId\|appId`); bound `PermissionStore` grants strictly to `grantScopeKey`; added `AppIdentityRegistryStore` (`SharedPrefsAppIdentityRegistryStore`) owner pinning; enforced `app/describe.appId == tools/list.appId`; quarantined duplicate/colliding `appId` endpoints as `IDENTITY_CONFLICT` without overwriting routes or leaking grants. | `android/phone-gateway/.../GatewayModels.kt`, `android/phone-gateway/.../PermissionStore.kt`, `android/phone-gateway/.../PhoneGateway.kt`, `android/phone-agent/.../PhoneAgentApplication.kt`, `android/phone-agent/.../MainActivity.kt`, `android/apps/test-fixtures/.../DuplicateAppIdFixtureService.kt` | `PhoneGatewayTest` (duplicate appId, unpinned collision, mismatched manifest), `PhoneAgentLifecycleE2eTest#verifyDuplicateAppIdCannotOverwritePinnedNotesOrInheritPermissions` | **PASS** |
| **P1: Protocol Response Validation** | Strict `AapCodec.parseResponse` & `parseResponseSafe` checking UTF-8 <= 64 KiB, key whitelist, strict `result`/`error` key mutual exclusion, strict `id` matching, `protocolVersion` match, `toolName` match, and error field types; `AapClient.callToolDetailed` converts all violations and transport exceptions into structured `EXECUTION_FAILED` without crashing. | `android/protocol-core/.../AapCodec.kt`, `android/protocol-core/.../AapTransport.kt`, `android/apps/test-fixtures/.../MalformedBinderFixtureService.kt` | `ProtocolCoreTests#clientRejectsMalformedMismatchedAndOversizedResponsesWithoutCrash`, `PhoneAgentLifecycleE2eTest#verifyMalformedBinderResponsesRejectedWithoutCrash` | **PASS** |
| **P2: Protocol Schema & Privacy** | Added `AapJsonNumbers` enforcing unified strict JSON `integer` (`^-?(0\|[1-9][0-9]*)$`) and finite `number` parsing across both `JsonSchemaValidator` and `NotesToolsFactory` (eliminating silent default fallback for invalid/exponent args); enforced JSON Schema keyword allowlist rejecting unsupported constraints (`$ref`, `oneOf`, `format`, etc.); stripped raw argument values and raw error messages from default `CallHistoryEntry`. | `android/protocol-core/.../AapJsonNumbers.kt`, `android/protocol-core/.../JsonSchemaValidator.kt`, `android/protocol-core/.../AapDispatcher.kt`, `android/apps/notes/.../NotesToolsFactory.kt`, `android/phone-gateway/.../GatewayModels.kt` | `ProtocolCoreTests#strictIntegerValidationRejectsFloatExponentAndString`, `ProtocolCoreTests#rejectsUnsupportedSchemaConstraints`, `PhoneGatewayTest#defaultDenyRevocationAndPrivacySafeCallHistory`, `PhoneAgentE2eBinderTest` (`limit: 1e1` rejected) | **PASS** |
| **P2: Environment & Script Isolation** | Added deterministic per-`PAOS_ENV_ROOT` hash suffix to `PAOS_AVD_NAME`; verified BOTH `emu avd name` and `emu avd path` in `emulator.sh verify-serial`; restricted `test.sh` to verified project emulator only; guarded all `adb uninstall` calls in `e2e-verify.sh` with `safe_uninstall`; auto-built all 8 debug/test APKs in `e2e-verify.sh`; enforced exact expected test count in `run_instrument`; auto-added custom in-repo `PAOS_ENV_ROOT` to `.git/info/exclude`. | `scripts/env.sh`, `scripts/bootstrap.sh`, `scripts/emulator.sh`, `scripts/doctor.sh`, `scripts/test.sh`, `scripts/e2e-verify.sh` | `./scripts/doctor.sh`, `./scripts/test.sh --jvm-only`, `./scripts/build.sh`, `./scripts/e2e-verify.sh` | **PASS** |

---

## 3. Supplementary Acceptance Matrix (Items 1–10)

| # | Acceptance Requirement | Status | Executed Command / Test | Sanitized Observed Evidence |
|---|---|---|---|---|
| **1** | Grant permission, create note, and revoke permission via real Phone Agent Compose UI | **PASS** | `PhoneAgentUiAndPersistenceTest#uiGrantCreateNoteAndVerifyPrivacySafeHistory` + `#verifyPersistedGrantAfterRestartReadsUiNoteAndRevokesViaUi` (`./scripts/e2e-verify.sh`) | Toggled real Material 3 switches (`switch_perm_paos.notes_notes.write`, `notes.read`), created note via `btn_invoke_notes.create` (`SUCCESS`), verified Notes UI rendered created note via `uiautomator dump`, verified `CallHistoryEntry` stored only keys & status, revoked via `btn_revoke_all_paos.notes`. (`OK (1 test)` in `2.761s` + `1.464s`) |
| **2** | Input and save note via real Notes Compose UI, then read via Phone Agent | **PASS** | `NotesUiComposeTest#createNoteThroughRealNotesComposeUi` followed by `PhoneAgentUiAndPersistenceTest#verifyPersistedGrantAfterRestartReadsUiNoteAndRevokesViaUi` | Tapped `fab_new_note`, typed title & body into `input_note_title` / `input_note_content`, tapped `btn_save_note` (`OK (1 test)` in `2.514s`). Phone Agent read the note over Binder via `notes.list` and `notes.get` after both apps were force-stopped. |
| **3** | Verify grant & revocation persist across app restarts using real `SharedPrefsPermissionStore` | **PASS** | `am force-stop com.paos.notes && am force-stop com.paos.phoneagent` between UI test phases (`./scripts/e2e-verify.sh`) | After first `force-stop` (`Processes after force-stop: none`), `SharedPrefsPermissionStore` retained grants and allowed `notes.list`/`notes.get` (`OK (1 test)` in `1.464s`). After UI revoke + second `force-stop`, both `notes.list` and `notes.create` returned `PERMISSION_DENIED` (`OK (1 test)` in `0.688s`). |
| **4** | Same-signed non-Gateway APP cannot bypass Notes permissions | **PASS** | `SameSignedCallerSecurityTest#sameSignedNonGatewayAppIsRejectedByNotesAgentService` (`com.paos.test.fixtures`, signed with `paos-dev.jks`) | Despite sharing the first-party signing key and holding `BIND_AGENT_APP`, calling `NotesAgentService` directly returned `PERMISSION_DENIED` (`OK (1 test)` in `0.052s`). |
| **5** | Duplicate `appId` does not overwrite original route or inherit permissions | **PASS** | `PhoneGatewayTest#duplicateAppIdNeverOverwritesPinnedRouteOrInheritsPermissions` + `PhoneAgentLifecycleE2eTest#verifyDuplicateAppIdCannotOverwritePinnedNotesOrInheritPermissions` | With `DuplicateAppIdFixtureService` claiming `paos.notes` alongside pinned `com.paos.notes`, Gateway kept `com.paos.notes` `CONNECTED`, marked fixture `IDENTITY_CONFLICT`, kept fixture grants empty, and routed `notes.create` to real `com.paos.notes` (`OK (1 test)` in `0.275s`). |
| **6** | Malformed responses, wrong response ID, and invalid arguments (including `1e1`) rejected without crash | **PASS** | `ProtocolCoreTests` + `PhoneAgentE2eBinderTest` + `PhoneAgentLifecycleE2eTest#verifyMalformedBinderResponsesRejectedWithoutCrash` | Over real Binder IPC, `wrong_id`, `wrong_tool`, `both_result_error`, `oversized` (>64 KiB), and `broken_json` all returned structured `EXECUTION_FAILED` (`OK (1 test)` in `0.110s`); `limit: 1e1` returned `INVALID_ARGUMENTS`. |
| **7** | Established Binder connection recovers after target process death | **PASS** | `PhoneAgentLifecycleE2eTest#verifyBinderProcessDeathRecoveryOnLiveConnection` | Established live Binder call (`notes.list`), executed `am force-stop com.paos.notes` mid-session via `UiAutomation`, immediately invoked `notes.list` on the same `PhoneGateway` without `rescanApps()` -> auto-rebound and succeeded (`OK (1 test)` in `0.958s`). |
| **8** | Real Binder slow response returns `EXECUTION_TIMEOUT` within timeout budget | **PASS** | `BoundedIpcExecutorTest` + `PhoneAgentLifecycleE2eTest#verifySlowBinderTimeoutAndIdempotentWriteRetry` | Calling `SlowBinderFixtureService` (`delayMs=1200`) with `timeoutMs=300` returned `EXECUTION_TIMEOUT` in `< 900ms` (real synchronous Binder timeout verified). |
| **9** | Write timeout retried with same `idempotencyKey` produces zero duplicate data | **PASS** | `PhoneAgentLifecycleE2eTest#verifySlowBinderTimeoutAndIdempotentWriteRetry` | After waiting `1500ms` for the slow remote write to finish committing, retrying `slow.create` with the identical `idempotencyKey` returned `SUCCESS` with `replayed=true` and `slow.count == countBefore + 1` (`OK (1 test)` in `3.115s`). |
| **10** | All original Phase 0 criteria (A–L) and tests pass | **PASS** | `./scripts/test.sh --jvm-only` + `./scripts/e2e-verify.sh` | All 17 JVM/unit tests (including 19 In-Memory conformance vectors) and all 16 Android instrumentation/UI tests (including 19 Binder conformance vectors, untrusted caller rejection, uninstall/reinstall recovery, and Logcat zero-leak check) passed. |

---

## 4. Sanitized Test Execution Summary

### Pure-JVM & Android Unit Tests (`./scripts/test.sh --jvm-only`)

| Test Suite | Tests | Failures | Errors | Duration |
|---|---:|---:|---:|---:|
| `com.paos.protocol.ProtocolCoreTests` (includes 19 JSON conformance vectors) | 6 | 0 | 0 | 0.087s |
| `com.paos.transport.binder.BinderConstantsTest` | 1 | 0 | 0 | 0.001s |
| `com.paos.transport.binder.BoundedIpcExecutorTest` | 2 | 0 | 0 | 0.368s |
| `com.paos.sdk.AgentAppRegistryTest` | 1 | 0 | 0 | 0.222s |
| `com.paos.gateway.PhoneGatewayTest` | 5 | 0 | 0 | 0.131s |
| `com.paos.notes.NotesMetadataTest` | 1 | 0 | 0 | 0.000s |
| `com.paos.phoneagent.PhoneAgentUnitTest` | 1 | 0 | 0 | 0.000s |
| **JVM / Unit Subtotal** | **17** | **0** | **0** | **0.809s** |

### Real Android 35 ARM64 Emulator Instrumentation & Compose UI Suite (`./scripts/e2e-verify.sh`)

Target verified: `emulator-5560` (`paos_api35_arm64_v8a_df5d888d`, `appId=10213` vs `appId=10214`).

| Instrumentation Invocation | Expected / Verified | Result | Duration |
|---|---|---|---|
| `NotesRoomTransactionTest` | `OK (1 test)` | **PASS** | 0.113s |
| `PhoneAgentE2eBinderTest` (E2E + 19 Binder conformance vectors) | `OK (2 tests)` | **PASS** | 0.960s |
| `NotesUiComposeTest#createNoteThroughRealNotesComposeUi` | `OK (1 test)` | **PASS** | 2.514s |
| `PhoneAgentUiAndPersistenceTest#uiGrantCreateNoteAndVerifyPrivacySafeHistory` | `OK (1 test)` | **PASS** | 2.761s |
| `PhoneAgentUiAndPersistenceTest#verifyPersistedGrantAfterRestartReadsUiNoteAndRevokesViaUi` | `OK (1 test)` | **PASS** | 1.464s |
| `PhoneAgentUiAndPersistenceTest#verifyPersistedRevocationAfterRestartBlocksCalls` | `OK (1 test)` | **PASS** | 0.688s |
| `PhoneAgentLifecycleE2eTest#verifyBinderProcessDeathRecoveryOnLiveConnection` | `OK (1 test)` | **PASS** | 0.958s |
| `SameSignedCallerSecurityTest#sameSignedNonGatewayAppIsRejectedByNotesAgentService` | `OK (1 test)` | **PASS** | 0.052s |
| `PhoneAgentLifecycleE2eTest#verifyDuplicateAppIdCannotOverwritePinnedNotesOrInheritPermissions` | `OK (1 test)` | **PASS** | 0.275s |
| `PhoneAgentLifecycleE2eTest#verifySlowBinderTimeoutAndIdempotentWriteRetry` | `OK (1 test)` | **PASS** | 3.115s |
| `PhoneAgentLifecycleE2eTest#verifyMalformedBinderResponsesRejectedWithoutCrash` | `OK (1 test)` | **PASS** | 0.110s |
| `UntrustedCallerSecurityTest#differentlySignedCallerCannotBindToNotesService` | `OK (1 test)` | **PASS** | 0.005s |
| `PhoneAgentLifecycleE2eTest#untrustedDecoyServiceIsRejectedDuringDiscovery` | `OK (1 test)` | **PASS** | 0.067s |
| `PhoneAgentLifecycleE2eTest#missingNotesAppReturnsAppUnavailableWithoutCrash` | `OK (1 test)` | **PASS** | 0.037s |
| `PhoneAgentE2eBinderTest#endToEndDiscoveryPermissionsCrudIdempotencyAndNegativeCasesOverBinder` (post-reinstall) | `OK (1 test)` | **PASS** | 0.437s |
| **Android Instrumentation / UI Subtotal** | **16 / 16 tests** | **PASS** | **13.556s** |

- **Additional Verified Checks**: Notes Compose UI rendering of agent-created note (`uiautomator dump`: `[PASS]`), Logcat private note body scan (`[PASS] Zero private note content bodies found in Logcat.`), and clean emulator shutdown leaving any external emulators untouched.

---

## 5. Phase 1 Gate Decision

All four P1 audit blockers (Binder timeout/concurrency/lifecycle, permission boundary, app identity binding, strict protocol response validation), both P2 hardening items (protocol schema/numeric/privacy rules, environment & script isolation), and all 10 supplementary UI/IPC/security verification requirements are **PASS** with real execution evidence and zero `FAIL` or `BLOCKED` items.

**Conclusion**: **Phase 0.1 (`v0.1.1`) closure is complete; the repository is ready to proceed into Phase 1.**
