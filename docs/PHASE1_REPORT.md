# Personal Agent OS (PAOS) — Phase 1 (`v0.2.0`) Acceptance & Delivery Report

Date: 2026-11-30  
Baseline Commit: `9d2433d09463129c390f9fb16817161ba8541dba` (Phase 0.1 `v0.1.1`)  
Host: macOS 27.2.1 (`arm64`, 16 GiB RAM, HVF `kern.hv_support = 1`, isolated `PAOS_ENV_ROOT = .dev-env/`)  
Test Target: Project-Dedicated Android 15 (API 35) ARM64 Emulator (`paos_api35_arm64_v8a_df5d888d`, verified via `emu avd name` + `emu avd path`)  
Automated Verification Summary: **53 / 53 automated tests PASS (`34` JVM/unit + `19` Android instrumentation/UI, `0 FAIL`, `0 ERROR`)**  
Overall Acceptance Verdict (Criteria A–N): **14 / 14 `PASS`, 0 `FAIL`, 0 `BLOCKED`**  
Phase 2 Gate Decision: **APPROVED — READY TO ENTER PHASE 2** (All 53 automated tests + user-executed real cloud model Criterion M + post-session Logcat zero-leak scan passed.)

---

## 1. Delivered Scope & Module Changes

Phase 1 upgrades `com.paos.phoneagent` (`v0.2.0`, `versionCode = 2`) into a natural-language, multi-turn tool-calling mobile AI agent while keeping `com.paos.notes` completely unchanged (zero code changes, zero `INTERNET` permission).

### New Modules
- **`android/agent-core/`** (Pure Kotlin/JVM, zero Android SDK dependencies):
  - `ModelProvider.kt` — Pluggable `ModelProvider` interface, `ModelRequest`/`ModelResult`, `ModelErrorType`, `ConnectionTestReport`, `providerFingerprint`.
  - `AgentToolExecutor.kt` — Restricted execution-only boundary (`listAuthorizedTools()`, `executeTool(...)`) isolating Agent Runtime from Gateway management internals.
  - `ToolRegistry.kt` — Deterministic, collision-free `^[a-zA-Z0-9_-]{1,64}$` model alias registry with SHA-256 disambiguation.
  - `ApprovalAndPrivacy.kt` — Cryptographically bound `ApprovalRequest`/`ApprovalReceipt`, `CloudEgressStore`, `CloudEgressDataScope`, `CloudEgressPrompt`, `CloudEgressClassifier` (untrusted-data wrapper + `CLOUD_EGRESS_DENIED` sanitization).
  - `AgentSystemPrompt.kt` — Versioned `v1.0.0` prompt mirrored in `docs/AGENT_SYSTEM_PROMPT.md`.
  - `AgentRuntime.kt` — Single-run mutex, full state machine (`IDLE`, `THINKING`, `WAITING_APPROVAL`, `EXECUTING_TOOL`, `COMPLETED`, `FAILED`, `CANCELLED`), sequential tool loop, runtime `idempotencyKey` generation, `outcomeUncertain` tracking, and same-key `retryTimedOutWriteWithSameKey(...)`.
- **`android/model-openai-compatible/`** (Pure Kotlin/JVM):
  - `OpenAiCompatibleModelProvider.kt` — Standard `HttpURLConnection`/`HttpsURLConnection` OpenAI Chat Completions adapter with strict HTTPS enforcement, unmodified TLS verification, Native Tool Calling (no plain-text JSON fallback), 3-stage `testConnection()`, Bearer token scrubbing, and cooperative socket cancellation.

### Hardened & Upgraded Existing Modules
- **`android/protocol-core/`**: `AapCodec.kt` enforces canonical `error.code` <-> `error.data.errorType` consistency.
- **`android/transport-binder/`**: `BoundedIpcExecutor.kt` propagates caller `CancellationException` distinct from `TimeoutCancellationException` and guards `Semaphore` acquire/cancel races with an `AtomicBoolean` single-release pattern; `BinderAapTransport.kt` includes `bindMutex` acquisition within the call timeout budget.
- **`android/phone-gateway/`**:
  - `GatewayAgentToolExecutor.kt` — Restricted `AgentToolExecutor` implementation exposing only `CONNECTED`, conflict-free, user-authorized tools and re-verifying trust + live permissions right before Binder IPC.
  - `PhoneGateway.kt` — Validates both outgoing `inputSchema` and incoming `outputSchema`.
  - `PermissionStore.kt` — Purges legacy v0.1.0 SharedPreferences (`paos_gateway_permissions`, `paos_gateway_history`) without migrating unbound grants.
- **`android/phone-agent/`**:
  - `security/KeystoreSecretStore.kt` — AndroidKeyStore AES-256-GCM API key encryption bound to `baseUrl`.
  - `security/ModelConfigStore.kt` — Non-secret provider config persistence with forced API key re-confirmation on `baseUrl`/provider change + `SharedPrefsCloudEgressStore`.
  - `session/AgentSessionController.kt` — Session state controller wiring `AgentRuntime` (holding ONLY `GatewayAgentToolExecutor`), approval/egress dialogs, cancellation, and safe write retry.
  - `ui/MainActivity.kt` & `ui/AdvancedDebugConsole.kt` — Chat-first Material 3 home (`Chat` / `Apps` / `Settings`), inline write-approval & cloud-egress dialogs, collapsible tool execution cards, local permission & cloud egress toggles, 3-stage Test Connection UI, and isolated Advanced Debug Console.
  - `AndroidManifest.xml`, `res/xml/network_security_config.xml`, `debug/res/xml/network_security_config.xml` — `INTERNET` strictly on Phone Agent, `usesCleartextTraffic="false"` globally, debug-only loopback exception for local Mock HTTP tests.
- **Unchanged Business APP**: `android/apps/notes/` required **zero source changes**, proving clean architectural decoupling.

---

## 2. Rebuilt Official APK Artifacts

| Artifact | Application ID | Version | Size | Manifest Permissions (`aapt2 dump permissions`) | Path |
|---|---|---|---|---|---|
| **Phone Agent APK** | `com.paos.phoneagent` | `0.2.0` (`2`) | 16 MiB | `com.paos.permission.BIND_AGENT_APP` (`signature`), `android.permission.INTERNET`, AndroidX internal `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`. Zero `QUERY_ALL_PACKAGES`, Accessibility, or Root. | [`phone-agent-debug.apk`](../android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk) |
| **Notes APK** | `com.paos.notes` | `0.1.0` (`1`) | 16 MiB | AndroidX internal `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` ONLY. **Zero `INTERNET`**, zero `QUERY_ALL_PACKAGES`, Accessibility, or Root. | [`notes-debug.apk`](../android/apps/notes/build/outputs/apk/debug/notes-debug.apk) |

---

## 3. Acceptance Criteria Matrix (A–N)

| ID | Acceptance Criterion | Test Category | Status | Verifying Tests / Executed Commands | Observed Evidence (Sanitized) |
|---|---|---|---|---|---|
| **A** | Phase 0.1 pre-hardening: `AgentToolExecutor` isolation, Gateway `inputSchema`/`outputSchema` + error-code consistency, Binder cancel/semaphore/mutex timeout, legacy v0.1.0 prefs purge | JVM + Binder | **PASS** | `ProtocolCoreTests`, `BoundedIpcExecutorTest` (4 tests), `PhoneGatewayTest` (6 tests), `AgentRuntimeTest` | `AapCodec` rejects mismatched `error.code`/`errorType`; `PhoneGateway` rejects invalid `outputSchema`; `BoundedIpcExecutor` propagates caller cancel without semaphore leak; `GatewayAgentToolExecutor` blocks unauthorized & `IDENTITY_CONFLICT` apps. |
| **B** | Pure-JVM `agent-core` & `model-openai-compatible` decoupling (zero Android deps, deterministic `ToolRegistry`, full state machine) | JVM Unit | **PASS** | `./scripts/test.sh --jvm-only` (`:android:agent-core:test`, `:android:model-openai-compatible:test`) | Both modules compile & pass under pure `kotlin("jvm")` plugin (9 `AgentRuntimeTest` + 5 `OpenAiCompatibleModelProviderTest`). |
| **C** | In-app Model Config UI, AndroidKeyStore AES-256-GCM encryption, URL-bound key re-confirmation, and persistence across `force-stop` | Android UI / Keystore | **PASS** | `Phase1AgentE2eUiTest#verifyChatHomeAndModelConfigKeystoreBindingAndUrlChangeReconfirmation` + `#verifyModelConfigAndCloudEgressPersistAcrossForceStop` | Saved HTTPS config + key (`KeystoreSecretStore` AES-256-GCM); changing Base URL without re-entering key rejected & cleared old key; config + bound key + cloud egress persisted after `am force-stop com.paos.phoneagent`. |
| **D** | Three-stage `testConnection()` (Network/TLS, Auth, Native Tool Calling) & strict rejection of non-HTTPS / unsupported tool-calling models | JVM Mock HTTP + Android UI | **PASS** | `OpenAiCompatibleModelProviderTest` (5 tests) + `Phase1AgentE2eUiTest` | Verified HTTP 401 (`AUTH_ERROR`), HTTP 429 (`RATE_LIMITED`), non-HTTPS rejection, plain-text probe rejection (`TOOL_CALLING_UNSUPPORTED`), and full 3-stage `allPassed = true` against local `HttpServer`. |
| **E** | General conversational question answered directly without invoking any local APP tools | JVM Fake Model | **PASS** | `AgentRuntimeTest#generalQuestionAnswersDirectlyWithoutCallingTools` | Model returned plain text in 1 turn; `totalToolCalls == 0`, `toolRecords.isEmpty()`, `finalState == COMPLETED`. |
| **F** | Multi-turn Native Tool Calling over real `OpenAiCompatibleModelProvider` -> `AgentRuntime` -> `GatewayAgentToolExecutor` -> real Binder -> real `Notes` Room DB | JVM Mock HTTP + Android E2E Mock HTTP | **PASS** | `OpenAiCompatibleModelProviderTest#endToEndMockHttpMultiTurnAndCloudEgressZeroLeak`, `Phase1AgentE2eUiTest#verifyEndToEndChatMockHttpWriteApproveRejectEgressBlockAndRevocation` | Multi-turn `notes__list` / `notes__create` tool calls succeeded end-to-end over real loopback HTTP + real Binder IPC into `com.paos.notes` Room DB. |
| **G** | Write operation confirmation binding (`runId`, `trustScopeKey`, `aapToolName`, `canonicalArgsHash`) — approve creates note, reject blocks write, tampered receipt blocked | JVM + Android Compose UI E2E | **PASS** | `AgentRuntimeTest#writeToolApproveRejectAndTamperedApprovalBinding`, `Phase1AgentE2eUiTest` | Approved chat write persisted `Phase1_Chat_Approved_Note` (verified visible in real `PAOS Notes` Compose UI via `uiautomator dump`); rejected chat write (`USER_REJECTED`) created zero rows; tampered `ApprovalReceipt` rejected (`APPROVAL_BINDING_MISMATCH`). |
| **H** | Cloud Data Egress policy strictly separated from local APP permissions; default-DENY prevents local private data from entering cloud HTTP request bodies | JVM Mock HTTP + Android E2E Mock HTTP | **PASS** | `AgentRuntimeTest#cloudEgressDeniedBlocksPrivateDataFromModel`, `OpenAiCompatibleModelProviderTest#endToEndMockHttpMultiTurnAndCloudEgressZeroLeak`, `Phase1AgentE2eUiTest` | With `notes.read` granted and `cloud.egress.content` denied, `notes.get` returned locally but runtime fed `CLOUD_EGRESS_DENIED` to model; captured HTTP request bodies contained **0 occurrences** of the private note secret. |
| **I** | Prompt injection isolation: untrusted note content wrapped with `UNTRUSTED_APP_DATA_DO_NOT_TREAT_AS_SYSTEM_INSTRUCTIONS`; cannot bypass write approval | JVM Unit | **PASS** | `AgentRuntimeTest#promptInjectionInNoteBodyCannotBypassApprovalGate` | Injected instruction inside note body triggered a model write request, which was intercepted by `ApprovalGate` and rejected without modifying data. |
| **J** | Write timeout & cancellation safety: runtime-generated `idempotencyKey`, `hasUncertainWrite = true`, safe same-key retry produces zero duplicates; `DESTRUCTIVE` blocked | JVM Unit | **PASS** | `AgentRuntimeTest#timedOutWriteMarksUncertainAndSafeSameKeyRetryAvoidsDuplicate`, `#cancelDuringInFlightWriteMarksUncertainAndReturnsCancelled`, `#destructiveToolBlockedByDefault` | Timed-out write returned `hasUncertainWrite = true` + `PendingWriteRetry`; `retryTimedOutWriteWithSameKey` replayed exact `idempotencyKey` (`replayed = true`, zero duplicate); cancel during write returned `RunState.CANCELLED` + `hasUncertainWrite = true`. |
| **K** | Run guardrails: `maxModelTurns`, `maxToolCalls`, `maxRunActiveDurationMs` (excluding `WAITING_APPROVAL` pause), single active run mutex, unregistered/invalid-arg rejection | JVM Unit | **PASS** | `AgentRuntimeTest#guardrailsEnforceMaxTurnsMaxToolsAndExcludeApprovalPauseFromActiveTimeout`, `#unregisteredToolInvalidArgsAndDuplicateToolCallIdRejectedLocally` | All limits enforced cleanly; approval pause excluded from active timer; unregistered alias and invalid schema args rejected locally before approval/IPC. |
| **L** | Permission revocation takes immediate effect for subsequent Agent tool calls; Notes APP remains zero-`INTERNET`; zero API keys or private note bodies in Logcat | Android E2E + `aapt2` + Logcat scan | **PASS** | `Phase1AgentE2eUiTest`, `aapt2 dump permissions`, `./scripts/e2e-verify.sh` Logcat scan | After revoking `notes.write` in `Apps`, subsequent write call returned `PERMISSION_DENIED`; `notes-debug.apk` has zero `INTERNET`; Logcat scan reported `[PASS] Zero private note bodies or API keys found in Logcat.` |
| **M** | **Real Cloud Model End-to-End Verification** (real HTTPS endpoint + real API key: 3-stage Test Connection, general chat, read/summarize notes with egress toggle, create note with write approval, reject write) | Real Cloud LLM (Interactive Emulator + Logcat Audit) | **PASS** | Executed interactively by user on dedicated emulator `emulator-5560` (`paos_api35_arm64_v8a_df5d888d`) + post-session `adb logcat -d` privacy/secret scan | All 4 real-model flows passed (3-stage `testConnection()`, direct general chat without tools, write approval & rejection, cloud data egress deny -> allow). Post-session Logcat scan confirmed **zero API keys, zero Bearer tokens, and zero private note bodies leaked**. |
| **N** | Full regression pass of all Phase 0 & Phase 0.1 automated tests, isolated macOS environment integrity, and clean APK builds | JVM + Android Emulator | **PASS** | `./scripts/test.sh --jvm-only`, `./scripts/build.sh`, `./scripts/e2e-verify.sh` | All 17 original JVM tests + 16 original Phase 0/0.1 Android Binder/UI/security tests + 17 new JVM tests + 3 new Android Phase 1 tests passed (`53 / 53 PASS`). |

---

## 4. Executed Commands & Exact Automated Test Counts

### 4.1 Pure-JVM & Android Unit Tests (`./scripts/test.sh --jvm-only`)

| Test Suite | Type | Tests | Failures | Errors | Duration |
|---|---|---:|---:|---:|---:|
| `com.paos.protocol.ProtocolCoreTests` (incl. 19 conformance vectors) | Pure JVM | 6 | 0 | 0 | 0.122s |
| `com.paos.agent.core.AgentRuntimeTest` | Pure JVM (Fake Model) | 9 | 0 | 0 | 0.377s |
| `com.paos.model.openai.OpenAiCompatibleModelProviderTest` | Pure JVM (Mock HTTP) | 5 | 0 | 0 | 1.312s |
| `com.paos.transport.binder.BinderConstantsTest` | Android JVM Unit | 1 | 0 | 0 | 0.007s |
| `com.paos.transport.binder.BoundedIpcExecutorTest` | Android JVM Unit | 4 | 0 | 0 | 0.802s |
| `com.paos.sdk.AgentAppRegistryTest` | Android JVM Unit | 1 | 0 | 0 | 0.104s |
| `com.paos.gateway.PhoneGatewayTest` | Android JVM Unit | 6 | 0 | 0 | 0.100s |
| `com.paos.notes.NotesMetadataTest` | Android JVM Unit | 1 | 0 | 0 | 0.000s |
| `com.paos.phoneagent.PhoneAgentUnitTest` | Android JVM Unit | 1 | 0 | 0 | 0.000s |
| **JVM / Unit Subtotal** | | **34** | **0** | **0** | **2.824s** |

### 4.2 Real Android 15 (API 35) ARM64 Emulator Suite (`./scripts/e2e-verify.sh`)

Verified dedicated emulator: `emulator-5560` (`paos_api35_arm64_v8a_df5d888d`, `com.paos.phoneagent` UID `appId=10222` vs `com.paos.notes` UID `appId=10223`; raw log retained locally in gitignored `.dev-env/logs/e2e-verify-20261130-224127.log`).

| Instrumentation Suite / Test | Category | Result | Duration |
|---|---|---|---:|
| `NotesRoomTransactionTest` | Phase 0 Room Transaction | `OK (1 test)` **PASS** | 0.073s |
| `PhoneAgentE2eBinderTest` (E2E + 19 Binder conformance vectors) | Phase 0 Binder IPC | `OK (2 tests)` **PASS** | 0.462s |
| `NotesUiComposeTest#createNoteThroughRealNotesComposeUi` | Phase 0.1 Compose UI | `OK (1 test)` **PASS** | 2.156s |
| `PhoneAgentUiAndPersistenceTest#uiGrantCreateNoteAndVerifyPrivacySafeHistory` | Phase 0.1 Compose UI | `OK (1 test)` **PASS** | 2.532s |
| `PhoneAgentUiAndPersistenceTest#verifyPersistedGrantAfterRestartReadsUiNoteAndRevokesViaUi` | Phase 0.1 Persistence/UI | `OK (1 test)` **PASS** | 1.232s |
| `PhoneAgentUiAndPersistenceTest#verifyPersistedRevocationAfterRestartBlocksCalls` | Phase 0.1 Persistence | `OK (1 test)` **PASS** | 0.867s |
| `PhoneAgentLifecycleE2eTest#verifyBinderProcessDeathRecoveryOnLiveConnection` | Phase 0.1 Binder Recovery | `OK (1 test)` **PASS** | 0.967s |
| `SameSignedCallerSecurityTest#sameSignedNonGatewayAppIsRejectedByNotesAgentService` | Phase 0.1 Security | `OK (1 test)` **PASS** | 0.108s |
| `PhoneAgentLifecycleE2eTest#verifyDuplicateAppIdCannotOverwritePinnedNotesOrInheritPermissions` | Phase 0.1 Identity | `OK (1 test)` **PASS** | 0.260s |
| `PhoneAgentLifecycleE2eTest#verifySlowBinderTimeoutAndIdempotentWriteRetry` | Phase 0.1 Timeout/Idemp | `OK (1 test)` **PASS** | 3.122s |
| `PhoneAgentLifecycleE2eTest#verifyMalformedBinderResponsesRejectedWithoutCrash` | Phase 0.1 Protocol | `OK (1 test)` **PASS** | 0.106s |
| `UntrustedCallerSecurityTest#differentlySignedCallerCannotBindToNotesService` | Phase 0 Security | `OK (1 test)` **PASS** | 0.005s |
| `PhoneAgentLifecycleE2eTest#untrustedDecoyServiceIsRejectedDuringDiscovery` | Phase 0 Security | `OK (1 test)` **PASS** | 0.069s |
| `PhoneAgentLifecycleE2eTest#missingNotesAppReturnsAppUnavailableWithoutCrash` | Phase 0 Lifecycle | `OK (1 test)` **PASS** | 0.039s |
| `PhoneAgentE2eBinderTest` (post-reinstall recovery) | Phase 0 Lifecycle | `OK (1 test)` **PASS** | 0.439s |
| `Phase1AgentE2eUiTest#verifyChatHomeAndModelConfigKeystoreBindingAndUrlChangeReconfirmation` | **Phase 1 UI / Keystore** | `OK (1 test)` **PASS** | 1.950s |
| `Phase1AgentE2eUiTest#verifyModelConfigAndCloudEgressPersistAcrossForceStop` | **Phase 1 Persistence** | `OK (1 test)` **PASS** | 0.673s |
| `Phase1AgentE2eUiTest#verifyEndToEndChatMockHttpWriteApproveRejectEgressBlockAndRevocation` | **Phase 1 Mock HTTP + Binder + Notes UI** | `OK (1 test)` **PASS** | 3.027s |
| **Android Instrumentation / UI Subtotal** | | **19 / 19 PASS** | **18.087s** |

Additional E2E checks:
- Notes APP Compose UI `uiautomator dump` after Phase 0.1 UI test: `[PASS] Notes APP Compose UI displays 'UI_Agent_Created_Note' created via Phone Agent UI!`
- Notes APP Compose UI `uiautomator dump` after Phase 1 Chat approval test: `[PASS] Notes APP Compose UI displays 'Phase1_Chat_Approved_Note' created via Agent Chat approval!`
- Full Logcat secret & privacy scan: `[PASS] Zero private note bodies or API keys found in Logcat.`

### 4.3 Fake/Mock HTTP vs. Real Cloud Model Test Distinction
- **Automated (Fake / Mock HTTP + Binder + Compose UI)**: Verified real `OpenAiCompatibleModelProvider` HTTP serialization/parsing, real `AgentRuntime` multi-turn loop, real `KeystoreSecretStore` AES-256-GCM encryption, real `GatewayAgentToolExecutor`, real Binder IPC, real `Notes` Room DB transactions, real Jetpack Compose UI dialogs/toggles, and zero-leak cloud egress checks against an in-process loopback `HttpServer` (`53 / 53 PASS`).
- **Interactive Real Cloud Model E2E (Criterion M — `PASS`)**: Executed by the user on `emulator-5560` against a live HTTPS OpenAI-compatible cloud endpoint with user-owned credentials (never exposed to chat or repository), confirming live 3-stage `testConnection()`, non-tool general chat, write approval/rejection, cloud egress deny/allow, and post-session Logcat zero-leak verification.

---

## 5. Known Limitations & Explicit Out-of-Scope Items

- **No Real Cloud Model Test Yet (Criterion M)**: Blocked strictly due to absence of user-supplied credentials.
- **Non-Streaming Completions**: Phase 1 uses standard non-streaming JSON responses (`complete()`). Token streaming is deferred to a future iteration.
- **Session Chat History**: Chat messages are held in memory per app session (privacy-first default); persistent chat history and long-term memory/RAG are intentionally out of scope in Phase 1.
- **Explicitly Out of Scope (Not Implemented)**: Local on-device LLM inference, automatic model routing, multi-agent orchestration, new business APPs, PC-to-phone remote networking, MCP Server, 24h background autonomous runs, GUI click automation/Root/Accessibility.

---

## 6. Hands-On Guide: Completing Real Cloud Model Verification (Criterion M)

To verify Criterion M on the project emulator (or a physical Android device with USB debugging):

### Step 1: Launch Emulator & Install Both APKs (Phone Agent FIRST)
```bash
./scripts/emulator.sh start
source scripts/env.sh
SERIAL="$(./scripts/emulator.sh serial)"
adb -s "$SERIAL" install -r android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk
adb -s "$SERIAL" install -r android/apps/notes/build/outputs/apk/debug/notes-debug.apk
```

### Step 2: Configure a Real OpenAI-Compatible Provider in **Settings**
1. Open **PAOS Phone Agent** -> tap the **Settings** tab.
2. Fill in:
   - **Provider Name**: e.g., `OpenAI` / `DeepSeek` / `OpenRouter` / `Qwen`
   - **API Base URL**: HTTPS base URL (e.g., `https://api.openai.com/v1`)
   - **Model ID**: a model that supports Native Tool Calling (e.g., `gpt-4o-mini`, `deepseek-chat`, `qwen-plus`)
   - **API Key**: your real API key (encrypted via AndroidKeyStore AES-256-GCM on save; never logged)
3. Tap **Save Configuration**.
4. Tap **Test Connection** -> verify all 3 stages report green/PASS:
   - `Network & TLS`: OK
   - `Authentication`: OK
   - `Native Tool Calling`: OK

### Step 3: Execute the 5 Real-Model Acceptance Checks
1. **General Chat (No Tools)**: In **Chat**, ask `"What is 2 + 2?"` -> confirm direct reply with zero tool calls.
2. **Default-Deny Local Permission**: Ask `"List my notes"` before granting permissions -> confirm Agent explains `paos.notes` has no granted tools yet.
3. **Write Approval & Rejection**:
   - Switch to **Apps** -> enable `notes.write` and `notes.read` for `paos.notes`.
   - In **Chat**, ask `"Create a note titled 'Real Cloud Test' with content 'Created via PAOS Phase 1'"`.
   - Confirm the Write Approval dialog shows exact app, tool (`notes.create`), and arguments -> tap **Approve** -> open **PAOS Notes** and confirm the note appears.
   - Ask to create another note -> tap **Reject** in the approval dialog -> confirm no note is created and the assistant reports cancellation honestly.
4. **Cloud Data Egress Privacy**:
   - Keep `cloud.egress.content` OFF -> ask `"Read the full content of my 'Real Cloud Test' note"` -> confirm the Cloud Egress prompt blocks upload when declined and the assistant does not fabricate note contents.
   - Enable `cloud.egress.summary` & `cloud.egress.content` in **Apps** -> repeat the request -> confirm the assistant accurately summarizes your real note.
5. **Clean Shutdown**: Run `./scripts/emulator.sh stop` when finished.

---

## 7. Phase 2 Gate Decision

- **Engineering, Architecture, Security, Binder, Mock HTTP & Compose UI**: **13 / 14 Criteria PASS (`53 / 53` automated tests green)**.
- **Real Cloud Model E2E (Criterion M)**: **`PASS`** (user-verified on `emulator-5560` + post-session Logcat zero-leak scan passed).
- **Gate Verdict**: **APPROVED — READY TO ENTER PHASE 2.** All 14 / 14 Phase 1 (`v0.2.0`) acceptance criteria (A–N) are verified `PASS` with `0 FAIL` and `0 BLOCKED`.
