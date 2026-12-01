# Personal Agent OS (PAOS) — Phase 2 (`v0.3.0`) Acceptance & Delivery Report

Date: 2026-12-01  
Baseline Commit: `b60887a0fb1df85bbd60f89a6f6b193a149fd861` (Phase 1.1 `v0.2.1`)  
Host: macOS 27.2.1 (`arm64`, 16 GiB RAM, HVF `kern.hv_support = 1`, isolated `PAOS_ENV_ROOT = .dev-env/`)  
Test Target: Project-Dedicated Android 15 (API 35) ARM64 Emulator (`paos_api35_arm64_v8a_df5d888d`, verified via `emu avd name` + `emu avd path`)  
Automated Verification Summary: **78 / 78 automated tests PASS (`48` JVM/Mock-HTTP/Unit + `30` Android Binder/Room/UI instrumentation, `0 FAIL`, `0 ERROR`)**  
Acceptance Criteria Verdict (A–P): **16 / 16 `PASS`, 0 `FAIL`, 0 `BLOCKED`**  
Phase 3 Gate Decision: **APPROVED — READY TO ENTER PHASE 3** (All 78/78 automated tests + user-executed real cloud model Criterion O cross-APP collaboration + post-session Logcat zero-leak scan passed.)

---

## 1. Delivered Scope & Architecture Changes

Phase 2 proves that PAOS scales cleanly to multiple independent Agent-native Android APPs orchestrated by a single generic `AgentRuntime` and `PhoneGateway`:

### 1.1 Phase 2 P1 Pre-Hardening (Section 4)
- **4.1 Durable Unresolved Write Blocking Across Process Restart**:
  - `PendingWriteJournal.save(...)` returns `Boolean` (`SharedPrefsPendingWriteJournal` uses synchronous `.commit()`). If journal persistence fails before IPC, `AgentRuntime` aborts dispatch (`JOURNAL_PERSIST_FAILED`).
  - `AgentRuntime` exposes `unresolvedWriteSummary: StateFlow<PersistedPendingWriteSummary?>` initialized from `pendingWriteJournal.load()` and blocks ALL new writes (`WRITE_PAUSED_PENDING_RESOLUTION`) whenever either in-memory `unresolvedWrite` or persisted journal exists—even after `am force-stop` when original arguments are gone. Old records are never overwritten; `startNewChat()`, model switches, and restarts never clear the lock.
  - `runMutex` enforces mutual exclusion across `executeRun`, `retryTimedOutWriteWithSameKey`, and `dismissUnresolvedWrite`.
  - `AdvancedDebugConsoleScreen` blocks manual execution of `WRITE`/`DESTRUCTIVE` tools while an unresolved write exists (`card_debug_write_blocked`).
- **4.2 Binder Communication Failure Uncertainty (`OUTCOME_UNKNOWN`)**:
  - `BinderAapTransport` explicitly distinguishes pre-dispatch (`dispatched=false, outcomeUnknown=false`) vs. post-dispatch (`dispatched=true, outcomeUnknown=true`) failures, checks `isBinderAlive` prior to sending, and refuses to silently auto-retry `DeadObjectException` on idempotent write calls—returning `dispatched=true, outcomeUnknown=true` instead.
  - `GatewayAgentToolExecutor` maps post-dispatch `APP_UNAVAILABLE`, `DeadObjectException`, `RemoteException`, and `EXECUTION_FAILED` on writes to `ToolExecutionStatus.OUTCOME_UNKNOWN`.
  - `AgentRuntime.retryTimedOutWriteWithSameKey` permits same-key retry ONLY when persistent `idempotencyRequired == true` and live tool definitions match approved snapshots.
- **4.3 Additional Hardening**:
  - Local write success is recorded immediately before awaiting Cloud Egress; cancelling during Cloud Egress preserves the confirmed `SUCCESS` write record honestly.
  - Live tool definition consistency (`sideEffect`, `inputSchema`, `outputSchema`, `outputDataClassification`, `idempotencyRequired`) is re-verified right before IPC execution (`TOOL_DEFINITION_CHANGED` on drift).
  - `OpenAiCompatibleModelProvider.sanitizeErrorMessage` scrubs `Bearer`, `sk-`, `api_key`, and `x-api-key` patterns.

### 1.2 New Independent PAOS Todo APP (`android/apps/todo`)
- Standalone APK (`com.paos.todo`, `appId = "paos.todo"`, `v0.1.0`), separate Android process/UID, private Room DB (`paos_todo.db`), zero `INTERNET` permission, built solely on `android/agent-sdk`.
- Shared `TodoRepository` powering standalone Material 3 Compose UI (`MainActivity.kt`) and 4 AAP tools (`todo.create`, `todo.list`, `todo.get`, `todo.complete`) with strict `YYYY-MM-DD` validation, deterministic sorting, atomic Room write idempotency, and strict `outputDataClassification` (`todo.list`/`todo.get` -> `private_content`; `todo.create`/`todo.complete` minimal receipts -> `metadata`).
- **Zero Todo-specific logic** added to `AgentRuntime`, `PhoneGateway`, or `Phone Agent`'s `AndroidManifest.xml`. `AgentSystemPrompt` bumped to `v1.1.0` with generic device local date injection and multi-step partial-failure honesty rules; `AppsManagementTab` dynamically renders each app's available tools list.

---

## 2. Rebuilt Official APK Artifacts

| Artifact | Application ID | Version | Size | Verified UID (Emulator) | Manifest Permissions (`aapt2 dump permissions`) | Path |
|---|---|---|---|---|---|---|
| **Phone Agent APK** | `com.paos.phoneagent` | `0.3.0` (`4`) | 16 MiB | `appId=10259` | `com.paos.permission.BIND_AGENT_APP` (`signature`), `android.permission.INTERNET`, AndroidX internal `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`. Zero `QUERY_ALL_PACKAGES`/Root/Accessibility. | [`phone-agent-debug.apk`](../android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk) |
| **Notes APK** | `com.paos.notes` | `0.1.1` (`2`) | 16 MiB | `appId=10260` | AndroidX internal ONLY. **Zero `INTERNET`**, zero dangerous/special permissions. | [`notes-debug.apk`](../android/apps/notes/build/outputs/apk/debug/notes-debug.apk) |
| **Todo APK** | `com.paos.todo` | `0.1.0` (`1`) | 16 MiB | `appId=10261` | AndroidX internal ONLY. **Zero `INTERNET`**, zero dangerous/special permissions. | [`todo-debug.apk`](../android/apps/todo/build/outputs/apk/debug/todo-debug.apk) |

---

## 3. Acceptance Criteria Matrix (A–P)

| ID | Criterion | Test Layer | Status | Verbatim Verifying Tests & Commands | Sanitized Evidence |
|---|---|---|---|---|---|
| **A** | Two P1 pre-hardening fixes complete with real Android tests | Pure JVM + Real Android Binder & Process Restart | **PASS** | `AgentRuntimeTest#persistedJournalBlocksWritesAcrossFreshRuntimeAndJournalFailureAbortsWrite`, `AgentRuntimeTest#cancelDuringCloudEgressPreservesCommittedLocalWriteAndLiveToolDriftIsRejected`, `PhoneAgentLifecycleE2eTest#verifyRealBinderCommitThenCrashMarksOutcomeUnknownAndSameKeyRetryReplaysWithoutDuplicate`, `Phase2PreHardeningRestartTest#phase1StartSlowWriteAndLeavePersistedUnresolvedJournal` + `am force-stop` + `#phase2AfterForceStopVerifyUnresolvedWriteBlocksNewWritesUntilResolved` | After real `am force-stop com.paos.phoneagent` mid-slow-write, restarted UI displayed `card_restored_write`, blocked new write (`WRITE_PAUSED_PENDING_RESOLUTION`, 0 DB inserts), and allowed new write only after explicit Dismiss. Remote commit-then-crash (`Process.killProcess`) produced `OUTCOME_UNKNOWN` and safe retry replayed with strictly `1` committed item. |
| **B** | Three independent APKs build, install, and run in separate processes | Real Android Emulator + `./scripts/build.sh` | **PASS** | `./scripts/build.sh`, `./scripts/e2e-verify.sh` | Built 3 official APKs (16M each); verified 3 distinct UIDs (`10259`, `10260`, `10261`) and 3 separate running processes. |
| **C** | Todo APP works standalone without Phone Agent | Real Android Room + Compose UI | **PASS** | `TodoRoomAndToolsTest#roomTransactionsFilteringSortingAndIdempotencyWorkEndToEnd`, `TodoUiComposeTest#standaloneTodoCreateFilterAndCompleteFlowWorks` | Created high-priority task with due date, filtered Pending/Completed, marked completed, and created pending task independently in `com.paos.todo`. |
| **D** | Notes and Todo both discovered via unified AAP v0.1 | Real Android Binder + Compose UI | **PASS** | `Phase2MultiAppE2eTest#verifySimultaneousDiscoveryPermissionIsolationAndAllTodoBinderTools` | `PhoneGateway` discovered `paos.notes` (3 tools) and `paos.todo` (4 tools) simultaneously (`CONNECTED`); Apps tab rendered both (`txt_tools_paos.notes`, `txt_tools_paos.todo`). |
| **E** | Complete permission & identity isolation between Notes and Todo | Real Android Binder + Untrusted Caller | **PASS** | `Phase2MultiAppE2eTest#verifySimultaneousDiscoveryPermissionIsolationAndAllTodoBinderTools`, `UntrustedCallerSecurityTest#differentlySignedCallerCannotBindToNotesService`, `UntrustedCallerSecurityTest#differentlySignedCallerCannotBindToTodoService`, `Phase2MultiAppE2eTest#verifyNotesRemainsOperationalWhenTodoIsUninstalled` | Notes grants rejected Todo (`PERMISSION_DENIED`); Todo grants rejected Notes (`PERMISSION_DENIED`); untrusted cert blocked with `SecurityException` on both services; uninstalling Todo left Notes operational. |
| **F** | All 4 Todo tools execute over real Binder IPC | Real Android Binder IPC | **PASS** | `Phase2MultiAppE2eTest#verifySimultaneousDiscoveryPermissionIsolationAndAllTodoBinderTools` | Verified `todo.create`, `todo.list` (returned manual UI task `UI_Manual_Pending_Task`), `todo.get`, and `todo.complete` over real Binder IPC. |
| **G** | Write confirmation & persistent idempotency effective | Room + Real Binder + Compose UI | **PASS** | `TodoRoomAndToolsTest`, `Phase2MultiAppE2eTest#verifySimultaneousDiscoveryPermissionIsolationAndAllTodoBinderTools`, `Phase2MultiAppE2eTest#verifyMockHttpCrossAppCollaborationAndPerAppPrivacyIsolation` | Same-key replay returned `replayed=true` with same `todoId`; conflicting args returned `IDEMPOTENCY_CONFLICT`; repeat `todo.complete` returned `alreadyCompleted=true` without mutating `completedAt`; every Agent write required explicit UI approval. |
| **H** | Notes -> Todo cross-APP task passes | Real Mock HTTP + AgentRuntime + Gateway + Binder + Notes/Todo Room DBs | **PASS** | `Phase2MultiAppE2eTest#verifyMockHttpCrossAppCollaborationAndPerAppPrivacyIsolation` (Scenario A) + `uiautomator dump` | Executed `notes.list` -> `notes.get` -> 2 consecutive approved `todo.create` calls (`Phase2_Todo_From_Notes_1`, `Phase2_Todo_From_Notes_2`); both confirmed in real Todo Room DB and rendered in PAOS Todo Compose UI (`[PASS]`). |
| **I** | Todo -> Notes cross-APP task passes | Real Mock HTTP + AgentRuntime + Gateway + Binder + Notes/Todo Room DBs | **PASS** | `Phase2MultiAppE2eTest#verifyMockHttpCrossAppCollaborationAndPerAppPrivacyIsolation` (Scenario B & C) | Executed `todo.list` -> approved `notes.create` (`Phase2_Daily_Summary_From_Todo` confirmed in real Notes Room DB) + combined `notes.list` & `todo.list` query (Scenario C). |
| **J** | Multi-APP partial failure reported honestly | Real Mock HTTP + AgentRuntime + Binder | **PASS** | `Phase2MultiAppE2eTest#verifyMockHttpCrossAppCollaborationAndPerAppPrivacyIsolation` (Scenario D) | Approved 1st `todo.create` (`Phase2_Partial_Approved` committed) and rejected 2nd (`Phase2_Partial_Rejected` absent from Todo DB); 1st write preserved without rollback or blind duplicate retry. |
| **K** | Per-APP Cloud Data Egress independently enforced | Real Mock HTTP (raw HTTP body inspection) + Logcat | **PASS** | `Phase2MultiAppE2eTest#verifyMockHttpCrossAppCollaborationAndPerAppPrivacyIsolation` (Scenario E) + `./scripts/e2e-verify.sh` Logcat scan | Kept Notes cloud egress ON while revoking Todo cloud egress -> captured HTTP request bodies contained **0** occurrences of `TODO_PRIVATE_SECRET_PHASE2_8841` and emitted `CLOUD_EGRESS_DENIED`; Logcat contained **0** private bodies or API keys. |
| **L** | Todo APP requires zero dedicated Agent Loop / Gateway dispatch code | Architecture & Code Audit | **PASS** | `AgentRuntime.kt`, `PhoneGateway.kt`, `PhoneAgent/AndroidManifest.xml` | Zero references to `todo` or `paos.todo` in `AgentRuntime`, `PhoneGateway`, or `Phone Agent` Manifest. |
| **M** | App development guide complete and faithful to code | Documentation | **PASS** | [`docs/APP_DEVELOPMENT_GUIDE.md`](APP_DEVELOPMENT_GUIDE.md), [`docs/TODO_APP.md`](TODO_APP.md) | Complete end-to-end onboarding guide backed by `TodoToolsFactory`, `TodoAgentService`, `TodoRepository`, and test suites. |
| **N** | Full regression pass of Phase 0, 0.1, 1, and 1.1 tests | JVM + Real Android 35 Emulator | **PASS** | `./scripts/test.sh --jvm-only`, `./scripts/e2e-verify.sh` | **48 / 48** JVM/Mock-HTTP/Unit tests + **30 / 30** Android instrumentation/Binder/UI tests = **78 / 78 PASS (`0 FAIL`, `0 ERROR`)**. |
| **O** | **Real Cloud Model Cross-APP Collaboration E2E** | Live HTTPS Cloud LLM (`deepseek-v4.1-flash`, Interactive Emulator + Logcat Audit) | **PASS** | Executed interactively by user on `emulator-5560` using synthetic test data + post-session `adb logcat -d` zero-leak scan | Verified live multi-turn `Notes -> Todo` (`notes.list` 41ms -> `notes.get` 6ms -> `todo.create` 95ms -> `todo.create` 5ms), partial rejection (1 approved, 1 denied reported honestly), and `Todo -> Notes` summary creation. Post-session Logcat scan confirmed **zero API keys, zero Bearer tokens, and zero note/todo contents leaked**. |
| **P** | macOS isolated project environment preserved | `./scripts/doctor.sh` | **PASS** | `./scripts/doctor.sh` | All JDK/SDK/Gradle/AVD/keystore artifacts remain strictly inside `PAOS_ENV_ROOT` (`.dev-env/`); zero `sudo`, zero Homebrew installs, zero `~/.gradle`. |

---

## 4. Executed Commands & Exact Automated Test Counts

### 4.1 Pure-JVM, Fake Model, Mock HTTP & Android Unit Tests (`./scripts/test.sh --jvm-only`)

| Test Suite | Layer | Tests | Failures | Errors | Duration |
|---|---|---:|---:|---:|---:|
| `com.paos.protocol.ProtocolCoreTests` (incl. 19 conformance vectors) | Pure JVM | 7 | 0 | 0 | 0.135s |
| `com.paos.agent.core.AgentRuntimeTest` | Pure JVM (Fake Model) | 16 | 0 | 0 | 0.745s |
| `com.paos.model.openai.OpenAiCompatibleModelProviderTest` | Pure JVM (Mock HTTP) | 9 | 0 | 0 | 1.338s |
| `com.paos.transport.binder.BinderConstantsTest` | Android JVM Unit | 1 | 0 | 0 | 0.010s |
| `com.paos.transport.binder.BoundedIpcExecutorTest` | Android JVM Unit | 4 | 0 | 0 | 0.802s |
| `com.paos.sdk.AgentAppRegistryTest` | Android JVM Unit | 1 | 0 | 0 | 0.126s |
| `com.paos.gateway.PhoneGatewayTest` | Android JVM Unit | 6 | 0 | 0 | 0.150s |
| `com.paos.notes.NotesMetadataTest` | Android JVM Unit | 1 | 0 | 0 | 0.000s |
| `com.paos.todo.TodoUnitTests` | **Phase 2 Todo Unit** | 2 | 0 | 0 | 0.028s |
| `com.paos.phoneagent.PhoneAgentUnitTest` | Android JVM Unit | 1 | 0 | 0 | 0.000s |
| **JVM / Unit Subtotal** | | **48** | **0** | **0** | **3.334s** |

### 4.2 Real Android 15 (API 35) ARM64 Emulator Suite (`./scripts/e2e-verify.sh`)

Log: `.dev-env/logs/e2e-verify-20261201-223306.log` (gitignored).

| Exact Instrumentation Test | Layer | Result | Duration |
|---|---|---|---:|
| `com.paos.notes.NotesRoomTransactionTest#manualAndAgentOperationsShareSingleRoomDatabaseWithAtomicIdempotency` | Phase 0 Room | `OK (1 test)` **PASS** | 0.090s |
| `com.paos.phoneagent.PhoneAgentE2eBinderTest` (2 tests incl. 19 Binder vectors) | Phase 0 Binder | `OK (2 tests)` **PASS** | 0.528s |
| `com.paos.notes.NotesUiComposeTest#createNoteThroughRealNotesComposeUi` | Phase 0.1 UI | `OK (1 test)` **PASS** | 1.932s |
| `com.paos.phoneagent.PhoneAgentUiAndPersistenceTest#uiGrantCreateNoteAndVerifyPrivacySafeHistory` | Phase 0.1 UI | `OK (1 test)` **PASS** | 2.585s |
| `com.paos.phoneagent.PhoneAgentUiAndPersistenceTest#verifyPersistedGrantAfterRestartReadsUiNoteAndRevokesViaUi` | Phase 0.1 Persist | `OK (1 test)` **PASS** | 1.185s |
| `com.paos.phoneagent.PhoneAgentUiAndPersistenceTest#verifyPersistedRevocationAfterRestartBlocksCalls` | Phase 0.1 Persist | `OK (1 test)` **PASS** | 0.719s |
| `com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyBinderProcessDeathRecoveryOnLiveConnection` | Phase 0.1 Binder | `OK (1 test)` **PASS** | 0.960s |
| `com.paos.test.fixtures.SameSignedCallerSecurityTest#sameSignedNonGatewayAppIsRejectedByNotesAgentService` | Phase 0.1 Security | `OK (1 test)` **PASS** | 0.054s |
| `com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyDuplicateAppIdCannotOverwritePinnedNotesOrInheritPermissions` | Phase 0.1 Identity | `OK (1 test)` **PASS** | 0.308s |
| `com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifySlowBinderTimeoutAndIdempotentWriteRetry` | Phase 0.1 Timeout | `OK (1 test)` **PASS** | 3.142s |
| `com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyMalformedBinderResponsesRejectedWithoutCrash` | Phase 0.1 Protocol | `OK (1 test)` **PASS** | 0.123s |
| `com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyRealBinderWriteCancelAndDuplicatePreventionWithSameKeyRetry` | Phase 1.1 Binder | `OK (1 test)` **PASS** | 6.045s |
| `com.paos.phoneagent.PhoneAgentLifecycleE2eTest#verifyRealBinderCommitThenCrashMarksOutcomeUnknownAndSameKeyRetryReplaysWithoutDuplicate` | **Phase 2 P1 Binder Commit-Crash** | `OK (1 test)` **PASS** | 1.082s |
| `com.paos.phoneagent.Phase2PreHardeningRestartTest#phase1StartSlowWriteAndLeavePersistedUnresolvedJournal` | **Phase 2 P1 Force-Stop Part 1** | `OK (1 test)` **PASS** | 0.867s |
| `com.paos.phoneagent.Phase2PreHardeningRestartTest#phase2AfterForceStopVerifyUnresolvedWriteBlocksNewWritesUntilResolved` | **Phase 2 P1 Force-Stop Part 2** | `OK (1 test)` **PASS** | 0.878s |
| `com.paos.untrusted.caller.UntrustedCallerSecurityTest` (`differentlySignedCallerCannotBindToNotesService` + `differentlySignedCallerCannotBindToTodoService`) | **Phase 0 + 2 Signature Security** | `OK (2 tests)` **PASS** | 0.006s |
| `com.paos.phoneagent.PhoneAgentLifecycleE2eTest#untrustedDecoyServiceIsRejectedDuringDiscovery` | Phase 0 Security | `OK (1 test)` **PASS** | 0.086s |
| `com.paos.phoneagent.PhoneAgentLifecycleE2eTest#missingNotesAppReturnsAppUnavailableWithoutCrash` | Phase 0 Lifecycle | `OK (1 test)` **PASS** | 0.071s |
| `com.paos.phoneagent.PhoneAgentE2eBinderTest` (post-reinstall recovery) | Phase 0 Lifecycle | `OK (1 test)` **PASS** | 0.466s |
| `com.paos.phoneagent.Phase1AgentE2eUiTest#launchesDirectlyToChatAndSavesEncryptedModelConfigViaSettingsUi` | Phase 1/1.1 UI | `OK (1 test)` **PASS** | 2.105s |
| `com.paos.phoneagent.Phase1AgentE2eUiTest#verifyModelConfigPersistedAcrossRestart` | Phase 1 Persist | `OK (1 test)` **PASS** | 0.637s |
| `com.paos.phoneagent.Phase1AgentE2eUiTest#mockHttpDrivesRealBinderNotesApproveRejectCloudEgressAndRevocation` | Phase 1/1.1 Mock HTTP | `OK (1 test)` **PASS** | 3.592s |
| `com.paos.phoneagent.Phase1AgentE2eUiTest#verifyModelSwitchRevocationAndNewChatSessionIsolationOverRealHttpAndBinder` | Phase 1.1 Isolation | `OK (1 test)` **PASS** | 2.574s |
| `com.paos.todo.TodoRoomAndToolsTest#roomTransactionsFilteringSortingAndIdempotencyWorkEndToEnd` | **Phase 2 Todo Room** | `OK (1 test)` **PASS** | 0.105s |
| `com.paos.todo.TodoUiComposeTest#standaloneTodoCreateFilterAndCompleteFlowWorks` | **Phase 2 Todo UI** | `OK (1 test)` **PASS** | 3.077s |
| `com.paos.phoneagent.Phase2MultiAppE2eTest#verifySimultaneousDiscoveryPermissionIsolationAndAllTodoBinderTools` | **Phase 2 Multi-APP Binder & UI** | `OK (1 test)` **PASS** | 1.233s |
| `com.paos.phoneagent.Phase2MultiAppE2eTest#verifyMockHttpCrossAppCollaborationAndPerAppPrivacyIsolation` | **Phase 2 Cross-APP Mock HTTP** | `OK (1 test)` **PASS** | 4.130s |
| `com.paos.phoneagent.Phase2MultiAppE2eTest#verifyNotesRemainsOperationalWhenTodoIsUninstalled` | **Phase 2 Uninstall Resilience** | `OK (1 test)` **PASS** | 0.648s |
| **Android Instrumentation / UI Subtotal** | | **30 / 30 PASS** | **39.228s** |

---

## 5. Automated vs. Real Cloud Model Testing Distinction

- **Automated (Verified `78 / 78 PASS`)**: Pure-JVM `AgentRuntimeTest` (Fake Model), Pure-JVM `OpenAiCompatibleModelProviderTest` (Mock HTTP), and Real Android 35 Emulator Suite (Real Binder IPC, Real Room DBs in 3 separate APKs, Real AndroidKeyStore, Real Compose UI, Real `am force-stop`, Real remote `Process.killProcess`, and Real Loopback Mock HTTP).
- **Real Cloud Model Cross-APP Collaboration (Criterion O — `PASS`)**: Executed interactively by the user on `emulator-5560` against a live HTTPS OpenAI-compatible cloud model (`deepseek-v4.1-flash`) using synthetic test data only, verifying autonomous `Notes -> Todo` extraction (2 approved todos), partial write rejection, `Todo -> Notes` summary saving, and post-session Logcat zero-leak audit.

---

## 6. Known Limitations & Explicit Out-of-Scope Items

- **No Cross-APP Distributed Transactions**: Partial failures across Notes and Todo are reported honestly without automatic rollback.
- **Todo v0.1.0 Scope**: Intentionally excludes folders/projects, recurring tasks, alarms, subtasks, tags, cloud sync, and deletion.
- **Explicitly Out of Scope (Not Implemented)**: Desktop Gateway, PC-phone networking, MCP Server, on-device local LLM inference, multi-agent systems, long-term memory/RAG, background autonomous jobs, APP event bus.

---

## 7. Hands-On Guide: Real Cloud Model Cross-APP Verification (Criterion O)

> **Privacy Rule**: Use synthetic test notes and todos only—never upload real personal data.

1. Start the project emulator in GUI mode and install all 3 APKs (**Phone Agent FIRST**):
   ```bash
   source scripts/env.sh
   adb -s "$SERIAL" install -r android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk
   adb -s "$SERIAL" install -r android/apps/notes/build/outputs/apk/debug/notes-debug.apk
   adb -s "$SERIAL" install -r android/apps/todo/build/outputs/apk/debug/todo-debug.apk
   ```
2. In **PAOS Notes**, create a synthetic test note titled `"Project Dev Notes"` with content `"Need to finish 1) Binder stability test (high priority) and 2) Publish App Dev Guide (normal priority)."`.
3. In **PAOS Phone Agent -> Settings**, configure your real HTTPS OpenAI-compatible provider & API Key -> run **Test Connection** (all 3 stages green).
4. In **Apps**, verify both **PAOS Notes** and **PAOS Todo** show `CONNECTED` with their tool lists -> enable local read/write permissions AND cloud egress permissions for both apps.
5. **Notes -> Todo Test**: In **Chat**, send: `"Read my Project Dev Notes and turn the action items into separate todos with appropriate priorities."`
   - Approve the first `todo.create` and second `todo.create` prompts -> confirm both tasks appear in **PAOS Todo**.
6. **Partial Rejection Test**: Ask to create 2 more todos -> approve the 1st, **Deny** the 2nd -> confirm the assistant reports 1 succeeded and 1 cancelled honestly.
7. **Todo -> Notes Test**: Send: `"Check my current todos and completion status, write a short daily summary, and save it to Notes."`
   - Approve `notes.create` -> confirm the summary note appears in **PAOS Notes**.

---

## 8. Phase 3 Gate Verdict

- **Automated Verification (Criteria A–N, P)**: **15 / 16 PASS (`78 / 78` automated tests green, `0 FAIL`)**.
- **Criterion O (Real Cloud Model Cross-APP Collaboration)**: **`PASS`** (user-verified on `emulator-5560` + post-session Logcat zero-leak scan passed).
- **Conclusion**: **APPROVED — Phase 2 (`v0.3.0`) is fully closed (`16 / 16 PASS`, `0 FAIL`, `0 BLOCKED`) and ready to enter Phase 3.**
