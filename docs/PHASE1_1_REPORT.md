# Personal Agent OS (PAOS) — Phase 1.1 (`v0.2.1`) Closure & Remediation Report

Date: 2026-11-30  
Baseline Commit: `53eb85ce569ab7067eae281f7e8117d620c8bc03` (Phase 1 `v0.2.0`)  
Host: macOS 27.2.1 (`arm64`, 16 GiB RAM, HVF `kern.hv_support = 1`, isolated `PAOS_ENV_ROOT = .dev-env/`)  
Test Target: Project-Dedicated Android 15 (API 35) ARM64 Emulator (`paos_api35_arm64_v8a_df5d888d`, verified via `emu avd name` + `emu avd path`)  
Automated Verification Summary: **65 / 65 automated tests PASS (`44` JVM/Mock-HTTP/Unit + `21` Android Binder/UI instrumentation, `0 FAIL`, `0 ERROR`)**  
Real Cloud Model Multi-Note E2E (`v0.2.1` APKs): **PENDING USER VERIFICATION** (requires user-provided cloud API credentials; never fabricated, not marked `PASS` prior to live execution)  
Phase 2 Gate Recommendation: **All Phase 1.1 engineering, real Binder, Mock HTTP, privacy, and regression fixes are `PASS`. Complete the brief user-operated real cloud model multi-note check on `v0.2.1` (Section 6) before formally kicking off Phase 2.**

---

## 1. Rebuilt Official APK Artifacts

| Artifact | Application ID | Version | Size | Manifest Permissions (`aapt2 dump permissions`) | Path |
|---|---|---|---|---|---|
| **Phone Agent APK** | `com.paos.phoneagent` | `0.2.1` (`3`) | 17 MiB | `com.paos.permission.BIND_AGENT_APP` (`signature`), `android.permission.INTERNET`, AndroidX internal `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`. Zero `QUERY_ALL_PACKAGES`, Accessibility, or Root. | [`phone-agent-debug.apk`](../android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk) |
| **Notes APK** | `com.paos.notes` | `0.1.1` (`2`) | 16 MiB | AndroidX internal `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` ONLY. **Zero `INTERNET`**, zero `QUERY_ALL_PACKAGES`, Accessibility, or Root. | [`notes-debug.apk`](../android/apps/notes/build/outputs/apk/debug/notes-debug.apk) |

---

## 2. Audit Remediation Mapping (Sections 1–5)

| Audit Area | Root Cause & Implemented Fix | Modified Files | Status |
|---|---|---|---|
| **1. Write Cancellation & `OUTCOME_UNKNOWN`** | Removed premature clearing of in-flight write state in `finally`; pre-recorded write operation (`PendingWriteRetry` with `WriteOperationState.IN_FLIGHT`, trustRef, canonical args hash, idempotencyKey) and metadata-only journal (`PendingWriteJournal`, zero private args) BEFORE IPC; propagated `CancellationException` in `AapClient.sendAndValidateEnvelope`; tagged transport/parse/protocol/outputSchema post-send errors with `outcomeUnknown=true` and mapped post-send write errors in `GatewayAgentToolExecutor` to `ToolExecutionStatus.OUTCOME_UNKNOWN`. | `AapCodec.kt`, `AapTransport.kt`, `PhoneGateway.kt`, `GatewayAgentToolExecutor.kt`, `AgentToolExecutor.kt`, `AgentRuntime.kt`, `ModelConfigStore.kt` | **PASS** |
| **2. Duplicate Write Prevention & Safe Resolution** | Exposed `AgentRuntime.unresolvedWrite`; paused ALL new write tool calls (including model retries with new `tool_call_id`s) with `WRITE_PAUSED_PENDING_RESOLUTION` whenever an `OUTCOME_UNKNOWN` write is unresolved; `retryTimedOutWriteWithSameKey` re-verifies canonical hash, live `listAuthorizedTools()` identity/permissions, and live `inputSchema` before replaying exact `idempotencyKey`; removed silent clearing of pending writes in `sendMessage` and `startNewChat`; added `SharedPrefsPendingWriteJournal` metadata-only post-restart warning banner (`card_restored_write`, never auto-re-executed) and explicit `dismissPendingWrite()` UI button. | `AgentRuntime.kt`, `ApprovalAndPrivacy.kt`, `ModelConfigStore.kt`, `AgentSessionController.kt`, `MainActivity.kt`, `PhoneAgentApplication.kt` | **PASS** |
| **3. Unified Data Privacy Policy (`DataClassification`)** | Added backward-compatible optional `outputDataClassification` (`public`, `metadata`, `private_content`, `sensitive`) on `ToolDescriptor` & `protocol/SPEC.md`; removed top-level field-name blacklist from `CloudEgressClassifier`; undeclared (`null`) tools default strictly to `PRIVATE_CONTENT`; enforced classification uniformly on **both read AND write** tool outputs; blocked `SENSITIVE` from automatic persistent upload (`SENSITIVE_ONE_TIME_ONLY`); declared classifications in `NotesToolsFactory` (`notes.create`/`notes.list` -> `metadata`, `notes.get` -> `private_content`). | `protocol/SPEC.md`, `AapModels.kt`, `NotesToolsFactory.kt`, `GatewayAgentToolExecutor.kt`, `AgentToolExecutor.kt`, `ApprovalAndPrivacy.kt`, `AgentRuntime.kt` | **PASS** |
| **4. Cross-Provider & Post-Revocation History Isolation** | Included `providerName` + canonical case-preserving `baseUrl` + `modelId` in `ModelProviderConfig.computeFingerprint()`; tagged `ModelMessage` with `@Transient` `providerFingerprint`, `egressProvenance`, and `oneTimeEgressScoped`; isolated sessions & cancelled active runs automatically on model config change or cloud egress revocation in `AgentSessionController`; re-verified every active persistent grant right before EVERY `modelProvider.complete(...)` call (`CLOUD_EGRESS_REVOKED`); bounded one-time `ALLOW_ONCE` strictly to the single run; added UI disclosure that revocation cannot recall already-transmitted data. | `ModelProvider.kt`, `AgentRuntime.kt`, `OpenAiCompatibleModelProvider.kt`, `AgentSessionController.kt`, `MainActivity.kt` | **PASS** |
| **5. Runtime Budget, Trimming, HTTP Redirects & URL Binding** | Bounded every tool call by remaining `maxRunActiveDurationMs`; replaced naive `.takeLast()` with atomic group-aware `AgentRuntime.trimWorkingMessages` enforcing both `maxContextMessages` and `maxContextChars` with zero orphaned `TOOL` messages; rejected truncated `finish_reason=length` mid-tool-call JSON and duplicate `tool_calls` IDs; set `conn.instanceFollowRedirects = false` and blocked all `3xx` redirects; introduced `EndpointUrlNormalizer` preserving path case sensitivity across HTTP requests, fingerprints, `KeystoreSecretStore`, and `ModelConfigStore`; guarded `AgentSessionController` with `sessionGeneration` so late responses from old tasks never enter a new chat; separated `"Verified Tool Execution (Local Gateway)"` UI header from assistant prose. | `AgentRuntime.kt`, `OpenAiCompatibleModelProvider.kt`, `KeystoreSecretStore.kt`, `ModelConfigStore.kt`, `AgentSessionController.kt`, `MainActivity.kt` | **PASS** |

---

## 3. Required Phase 1.1 Test Matrix (Section 6 Items 1–12)

Every class and method name below was verified directly from JUnit XML reports and the Android instrumentation execution log (`.dev-env/logs/e2e-verify-20261130-233105.log`).

| # | Required Verification Scenario | Test Layer | Exact Test Class & Method Name | Status | Sanitized Observed Evidence |
|---|---|---|---|---|---|
| **1** | Cancel task during **real Binder** write -> `OUTCOME_UNKNOWN` | **Real Android Binder IPC** (Emulator) + Pure JVM | `com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyRealBinderWriteCancelAndDuplicatePreventionWithSameKeyRetry`, `com.paos.agent.core.AgentRuntimeTest#cancelDuringInFlightWriteMarksOutcomeUnknownAndPersistsMetadataOnlyJournal`, `com.paos.protocol.ProtocolCoreTests#aapClientPropagatesCancellationExceptionAndSupportsBackwardCompatibleDataClassification` | **PASS** | Over real Binder to `SlowBinderFixtureService` (`delayMs=1200`), cancelling mid-IPC produced `RunState.CANCELLED`, `hasUncertainWrite=true`, `unresolvedWrite.state=OUTCOME_UNKNOWN`, `cancelModelTurns=1`, and metadata-only journal (`0` private args). |
| **2** | After timeout, model retries same write with new `tool_call_id` -> blocked, zero duplicate key/write | **Real Android Binder IPC** (Emulator) + Pure JVM | `com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyRealBinderWriteCancelAndDuplicatePreventionWithSameKeyRetry`, `com.paos.agent.core.AgentRuntimeTest#timedOutWriteBlocksModelDuplicateAttemptWithNewToolCallIdUntilResolved` | **PASS** | Both after real Binder cancel and real Binder timeout (`300ms` vs `1200ms`), model retry with new `tool_call_id` returned `WRITE_PAUSED_PENDING_RESOLUTION`; `slow.count` stayed `count0 + 1` / `count0 + 2` (zero duplicate writes). |
| **3** | Explicit safe retry with original `idempotencyKey` -> DB/store written strictly once | **Real Android Binder IPC** (Emulator) + Pure JVM | `com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyRealBinderWriteCancelAndDuplicatePreventionWithSameKeyRetry`, `com.paos.agent.core.AgentRuntimeTest#timedOutWriteBlocksModelDuplicateAttemptWithNewToolCallIdUntilResolved` | **PASS** | `runtime.retryTimedOutWriteWithSameKey(...)` returned `ToolExecutionStatus.REPLAYED`, reused identical `idempotencyKey`, cleared unresolved state & journal, and verified `slow.count` incremented by strictly `1`. |
| **4** | Write operation returns private fields -> when unauthorized, NEVER enters model HTTP request | **JVM Mock HTTP** + **Android Emulator Mock HTTP + Real Binder** | `com.paos.model.openai.OpenAiCompatibleModelProviderTest#writeOutputPrivateFieldsAndUndeclaredNestedFieldsNeverEnterHttpRequestsWhenUnauthorized`, `com.paos.phoneagent.Phase1AgentE2eUiTest#mockHttpDrivesRealBinderNotesApproveRejectCloudEgressAndRevocation` | **PASS** | Captured raw HTTP bodies contained **0** occurrences of `WRITE_RETURN_PRIVATE_TOKEN_5512` (JVM Mock HTTP) and **0** occurrences of `notes.create`'s returned `noteId` (Android E2E when egress denied), while local note persisted in Room DB. |
| **5** | Nested object or unknown field containing private data -> NOT misclassified as ordinary summary | **JVM Mock HTTP** + Pure JVM | `com.paos.model.openai.OpenAiCompatibleModelProviderTest#writeOutputPrivateFieldsAndUndeclaredNestedFieldsNeverEnterHttpRequestsWhenUnauthorized`, `com.paos.agent.core.AgentRuntimeTest#sensitiveAndOneTimeEgressScopesCannotBeAutomaticallyReused` | **PASS** | Tool omitting `outputDataClassification` (`null`) returning `{"envelope":{"opaqueData":"NESTED_UNKNOWN_FIELD_SECRET_7741"}}` defaulted to `PRIVATE_CONTENT`, was blocked even with `APP_SUMMARY` granted, and had **0** occurrences in captured HTTP bodies. `SENSITIVE` was never persistently auto-allowed. |
| **6** | Model A reads & summarizes private note -> switch to Model B -> capture full HTTP request -> zero private leakage | **JVM Mock HTTP** (2 servers) + **Android Emulator Mock HTTP + Real Binder Notes** (2 servers) | `com.paos.model.openai.OpenAiCompatibleModelProviderTest#switchingModelProviderOrRevokingCloudEgressPreventsHistoryLeakageInHttpBodies`, `com.paos.phoneagent.Phase1AgentE2eUiTest#verifyModelSwitchRevocationAndNewChatSessionIsolationOverRealHttpAndBinder` | **PASS** | After Model A summarized real note from `PAOS Notes`, switching `ModelConfigStore` to Model B isolated the session; captured HTTP request body sent to Model B contained **0** occurrences of `SUPER_PRIVATE_MEDICAL_SUMMARY_3319` / `PRIVATE_PHASE1_1_ISOLATION_TOKEN_6021`. |
| **7** | Revoke cloud data egress -> subsequent HTTP requests contain ZERO revoked data | **JVM Mock HTTP** + **Android Emulator Mock HTTP + Real Binder Notes** | `com.paos.model.openai.OpenAiCompatibleModelProviderTest#switchingModelProviderOrRevokingCloudEgressPreventsHistoryLeakageInHttpBodies`, `com.paos.phoneagent.Phase1AgentE2eUiTest#verifyModelSwitchRevocationAndNewChatSessionIsolationOverRealHttpAndBinder` | **PASS** | After `cloudEgressStore.revoke(...)`, subsequent HTTP request body to Model A contained **0** occurrences of revoked summary markers. |
| **8** | Long task & chained tool calls cannot exceed total active Run duration budget | Pure JVM | `com.paos.agent.core.AgentRuntimeTest#chainedToolCallsCannotExceedOverallActiveRunDurationBudget` | **PASS** | With `maxRunActiveDurationMs=350ms` and 4 chained `180ms` tools, execution halted cleanly with `RunState.FAILED` after `<= 2` tool calls within budget. |
| **9** | After context trimming, Tool Calling messages conform to model API protocol (zero orphaned TOOL messages) | Pure JVM | `com.paos.agent.core.AgentRuntimeTest#trimWorkingMessagesPreservesAtomicToolCallingGroupsWithoutOrphanedToolMessages` | **PASS** | Preserved `SYSTEM` at index `0`, respected `maxContextMessages` & `maxContextChars`, kept newest `ASSISTANT(tool_calls)` + matching `TOOL` messages atomically intact, and asserted `0` orphaned `TOOL` messages. |
| **10** | HTTP redirects cannot forward credentials or private requests to unauthorized endpoints/hosts | **JVM Mock HTTP** (2 servers) | `com.paos.model.openai.OpenAiCompatibleModelProviderTest#blocksHttpRedirectsWithoutForwardingCredentialsOrPrivateBody`, `com.paos.model.openai.OpenAiCompatibleModelProviderTest#normalizesUrlPreservingPathCaseAndRejectsTruncatedToolCallOutput` | **PASS** | Server 1 returned `HTTP 307` redirecting to Server 2 -> provider returned `ModelErrorType.NETWORK_ERROR` and Server 2 recorded **0 hits** (`Authorization` header and body never forwarded). Path case sensitivity preserved in URL normalization and Keystore binding. |
| **11** | After user starts New Chat, late response from old task does NOT pollute new session | **Android Emulator Compose UI / SessionController + Mock HTTP** | `com.paos.phoneagent.Phase1AgentE2eUiTest#verifyModelSwitchRevocationAndNewChatSessionIsolationOverRealHttpAndBinder` | **PASS** | Started slow Model A query (`700ms`), called `session.startNewChat()` after `150ms`, waited `1000ms` -> `session.messages.value` contained **0** `STALE_LATE_RESPONSE_MUST_NOT_APPEAR` messages. |
| **12** | Full regression pass of Phase 0, Phase 0.1, and Phase 1 tests | **JVM + Real Android 35 Emulator** | `./scripts/test.sh --jvm-only` + `./scripts/e2e-verify.sh` | **PASS** | **44 / 44** JVM/Mock-HTTP/Unit tests + **21 / 21** Android instrumentation/Binder/UI tests = **65 / 65 PASS (`0 FAIL`, `0 ERROR`)**; Logcat zero-leak check passed; Notes Compose UI rendered created notes. |

---

## 4. Executed Commands & Exact Automated Test Counts

### 4.1 Pure-JVM, Fake Model, Mock HTTP & Android Unit Tests (`./scripts/test.sh --jvm-only`)

| Test Suite | Layer | Tests | Failures | Errors | Duration |
|---|---|---:|---:|---:|---:|
| `com.paos.protocol.ProtocolCoreTests` (incl. 19 conformance vectors) | Pure JVM | 7 | 0 | 0 | 0.135s |
| `com.paos.agent.core.AgentRuntimeTest` | Pure JVM (Fake Model) | 14 | 0 | 0 | 0.763s |
| `com.paos.model.openai.OpenAiCompatibleModelProviderTest` | Pure JVM (Mock HTTP) | 9 | 0 | 0 | 1.371s |
| `com.paos.transport.binder.BinderConstantsTest` | Android JVM Unit | 1 | 0 | 0 | 0.011s |
| `com.paos.transport.binder.BoundedIpcExecutorTest` | Android JVM Unit | 4 | 0 | 0 | 0.797s |
| `com.paos.sdk.AgentAppRegistryTest` | Android JVM Unit | 1 | 0 | 0 | 0.092s |
| `com.paos.gateway.PhoneGatewayTest` | Android JVM Unit | 6 | 0 | 0 | 0.104s |
| `com.paos.notes.NotesMetadataTest` | Android JVM Unit | 1 | 0 | 0 | 0.000s |
| `com.paos.phoneagent.PhoneAgentUnitTest` | Android JVM Unit | 1 | 0 | 0 | 0.000s |
| **JVM / Unit Subtotal** | | **44** | **0** | **0** | **3.273s** |

### 4.2 Real Android 15 (API 35) ARM64 Emulator Suite (`./scripts/e2e-verify.sh`)

Log: `.dev-env/logs/e2e-verify-20261130-233105.log` (gitignored).

| Exact Instrumentation Test | Layer | Result | Duration |
|---|---|---|---:|
| `com.paos.notes.NotesRoomTransactionTest#manualAndAgentOperationsShareSingleRoomDatabaseWithAtomicIdempotency` | Real Room DB | `OK (1 test)` **PASS** | 0.079s |
| `com.paos.phoneagent.PhoneAgentE2eBinderTest` (`endToEndDiscoveryPermissionsCrudIdempotencyAndNegativeCasesOverBinder` + `conformanceVectorsMatchOverRealBinderTransport`) | Real Binder IPC (19 vectors) | `OK (2 tests)` **PASS** | 0.479s |
| `com.paos.notes.NotesUiComposeTest#createNoteThroughRealNotesComposeUi` | Real Compose UI | `OK (1 test)` **PASS** | 1.896s |
| `com.paos.phoneagent.PhoneAgentUiAndPersistenceTest#uiGrantCreateNoteAndVerifyPrivacySafeHistory` | Real Compose UI + Binder | `OK (1 test)` **PASS** | 2.481s |
| `com.paos.phoneagent.PhoneAgentUiAndPersistenceTest#verifyPersistedGrantAfterRestartReadsUiNoteAndRevokesViaUi` | Real Persistence + UI | `OK (1 test)` **PASS** | 1.180s |
| `com.paos.phoneagent.PhoneAgentUiAndPersistenceTest#verifyPersistedRevocationAfterRestartBlocksCalls` | Real Persistence | `OK (1 test)` **PASS** | 0.854s |
| `com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyBinderProcessDeathRecoveryOnLiveConnection` | Real Binder Recovery | `OK (1 test)` **PASS** | 0.944s |
| `com.paos.test.fixtures.SameSignedCallerSecurityTest#sameSignedNonGatewayAppIsRejectedByNotesAgentService` | Real Binder Security | `OK (1 test)` **PASS** | 0.056s |
| `com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyDuplicateAppIdCannotOverwritePinnedNotesOrInheritPermissions` | Real Identity Pinning | `OK (1 test)` **PASS** | 0.283s |
| `com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifySlowBinderTimeoutAndIdempotentWriteRetry` | Real Binder Timeout | `OK (1 test)` **PASS** | 3.131s |
| `com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyMalformedBinderResponsesRejectedWithoutCrash` | Real Binder Protocol | `OK (1 test)` **PASS** | 0.126s |
| `com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyRealBinderWriteCancelAndDuplicatePreventionWithSameKeyRetry` | **Phase 1.1 Real Binder Cancel / Idempotency** | `OK (1 test)` **PASS** | 6.054s |
| `com.paos.untrusted.caller.UntrustedCallerSecurityTest#differentlySignedCallerCannotBindToNotesService` | Real Signature Security | `OK (1 test)` **PASS** | 0.004s |
| `com.paos.phoneagent.PhoneAgentLifecycleE2eTest#untrustedDecoyServiceIsRejectedDuringDiscovery` | Real Discovery Security | `OK (1 test)` **PASS** | 0.068s |
| `com.paos.phoneagent.PhoneAgentLifecycleE2eTest#missingNotesAppReturnsAppUnavailableWithoutCrash` | Real Lifecycle | `OK (1 test)` **PASS** | 0.041s |
| `com.paos.phoneagent.PhoneAgentE2eBinderTest#endToEndDiscoveryPermissionsCrudIdempotencyAndNegativeCasesOverBinder` (post-reinstall) | Real Lifecycle | `OK (1 test)` **PASS** | 0.451s |
| `com.paos.phoneagent.Phase1AgentE2eUiTest#launchesDirectlyToChatAndSavesEncryptedModelConfigViaSettingsUi` | Real Keystore / URL Case / UI | `OK (1 test)` **PASS** | 2.088s |
| `com.paos.phoneagent.Phase1AgentE2eUiTest#verifyModelConfigPersistedAcrossRestart` | Real Persistence | `OK (1 test)` **PASS** | 0.966s |
| `com.paos.phoneagent.Phase1AgentE2eUiTest#mockHttpDrivesRealBinderNotesApproveRejectCloudEgressAndRevocation` | **Real Mock HTTP + Binder + UI + Write Egress** | `OK (1 test)` **PASS** | 4.112s |
| `com.paos.phoneagent.Phase1AgentE2eUiTest#verifyModelSwitchRevocationAndNewChatSessionIsolationOverRealHttpAndBinder` | **Phase 1.1 Real Model Switch + Revocation + New Chat** | `OK (1 test)` **PASS** | 2.299s |
| **Android Instrumentation / UI Subtotal** | | **21 / 21 PASS** | **27.588s** |

- **Notes Compose UI Rendering**: Both `UI_Agent_Created_Note` and `Phase1_Chat_Approved_Note` verified via `uiautomator dump`.
- **Logcat Privacy Scan**: `[PASS] Zero private note bodies or API keys found in Logcat.`

---

## 5. Clear Distinction Across Test Layers

- **Fake Model (Pure JVM)**: `AgentRuntimeTest` (14 tests) — deterministic scripted `ModelProvider` verifying state machine, cancellation, duplicate-write pause, active time budget, atomic group trimming, and `SENSITIVE`/one-time egress scope.
- **Mock HTTP (Pure JVM)**: `OpenAiCompatibleModelProviderTest` (9 tests) — real `HttpURLConnection` against loopback `HttpServer` verifying HTTP 307 redirect blocking, case-preserving URL normalization, truncated `finish_reason=length`, write-output & undeclared-nested-output zero HTTP leakage, Model A -> Model B zero HTTP leakage, and post-revocation zero HTTP leakage.
- **Real Android Emulator (Real Binder IPC + Real Room DB + Real Keystore + Real Compose UI + Loopback Mock HTTP)**: 21 instrumentation tests verifying real cross-process Binder cancellation (`OUTCOME_UNKNOWN`), duplicate-write prevention, same-key retry (`REPLAYED`), Keystore encryption & path-case binding, Model A/B switching, egress revocation, and New Chat isolation.
- **Real Cloud Model (Live HTTPS Third-Party LLM)**:
  - On Phase 1 (`v0.2.0`): User completed single-note 3-stage `testConnection()`, non-tool chat, write approval/reject, and cloud egress deny/allow with post-session Logcat zero-leak verification.
  - On Phase 1.1 (`v0.2.1`): **Multi-note reading, summarization, and creating a new summary note against a real cloud model has NOT yet been re-executed on the rebuilt `v0.2.1` APKs** (explicitly marked **PENDING USER VERIFICATION** below; no real user private notes are ever read or uploaded by automation).

---

## 6. Pending User Verification: Real Cloud Model Multi-Note E2E (`v0.2.1`)

> **Important Privacy Rule**: Create synthetic test notes only (never use real personal/private notes).

1. Start the project emulator in interactive GUI mode and install the rebuilt `v0.2.1` APKs (Phone Agent first):
   - `android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk`
   - `android/apps/notes/build/outputs/apk/debug/notes-debug.apk`
2. In **PAOS Notes**, manually create 2 synthetic test notes (e.g., `"Synthetic Note 1"` = `"Alpha milestone done"`, `"Synthetic Note 2"` = `"Beta milestone due Friday"`).
3. In **PAOS Phone Agent -> Settings**, configure your real HTTPS OpenAI-compatible provider & API Key -> run **Test Connection** (all 3 stages green).
4. In **Apps**, enable `notes.read`, `notes.write`, `cloud.egress.summary`, and `cloud.egress.content` for `paos.notes`.
5. In **Chat**, ask: `"Read my two synthetic test notes, summarize them, and create a new note titled 'Combined Summary' with that summary."`
   - Verify multi-turn tool calls (`notes.list` -> `notes.get` x2 -> `notes.create` with **Write Approval** modal) complete cleanly and `"Combined Summary"` appears in **PAOS Notes**.
6. Verify **Apps -> Revoke Cloud Egress** clears context and check Logcat contains zero API keys or test note contents.

---

## 7. Phase 2 Gate Recommendation

- All **65 / 65** automated tests (including real Binder in-flight write cancel, duplicate-write blocking, same-key idempotent retry, unified `DataClassification` privacy enforcement, HTTP redirect blocking, cross-provider & post-revocation HTTP zero-leakage, and full Phase 0 / 0.1 / 1 regressions) are **`PASS`**.
- **Recommendation**: Once the user completes the 2-minute real cloud model multi-note verification on the rebuilt `v0.2.1` APKs (Section 6), **Phase 1.1 is fully closed and approved to enter Phase 2**.
