# PAOS Phase 3.5 (`v0.4.5`) Scheduled Tasks & Proactive Agent Acceptance Report

## 1. Executive Summary

- **Base Commit**: `7a7df856495b2f47f6df94e98b7ebc1a42462e18` (Phase 3.4 `v0.4.4`)
- **Versions & Official APKs Delivered**:
  - **PAOS Phone Agent (`com.paos.phoneagent`)**: `v0.4.5` (`versionCode = 10`) — `android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk` (`20M`)
  - **PAOS Calendar (`com.paos.calendar`)**: `v0.1.1` (`versionCode = 2`, unchanged; zero `INTERNET` & zero system calendar permissions verified via `aapt2`) — `android/apps/calendar/build/outputs/apk/debug/calendar-debug.apk` (`17M`)
  - **PAOS Notes (`com.paos.notes`)**: `v0.1.2` (`versionCode = 3`, unchanged) — `android/apps/notes/build/outputs/apk/debug/notes-debug.apk` (`17M`)
  - **PAOS Todo (`com.paos.todo`)**: `v0.1.1` (`versionCode = 2`, unchanged) — `android/apps/todo/build/outputs/apk/debug/todo-debug.apk` (`17M`)
- **Objective**: First close all Phase 3.4 security & lifecycle pre-fixes (strict tool-call completion validation, history provenance & cloud-egress revocation cleanup, voice input lifecycle/generation hardening, and history streaming/tombstone safety), then deliver a safe, read-only, Android WorkManager-scheduled Proactive Agent system supporting deterministic Local Rule tasks (zero cloud calls) and read-only AI Analysis tasks reusing the single shared `AgentRuntime` and `RunCoordinator`.
- **Automated Verification Result**: **180 distinct automated tests (182 total test executions) PASSED** (**124** JVM/unit/real-mTLS/resource-integrity tests + **56** distinct / **58** executed Android Emulator E2E instrumentation passes; `0` failures, `0` errors, `0` skipped), including **real Android `WorkManager` automatic triggering** of `ScheduledTaskWorker` + real Binder queries + raw SQLite ciphertext audits + cold-restart encrypted persistence + static `aapt2` permission audits + bilingual UI screenshots + Logcat zero-leak scan.
- **Scope Discipline**: No new business APPs added; zero unattended writes; zero exact-alarm / battery-exemption permissions; Phase 4 (Agent-Ailoop, Codex, MCP, remote Harness, long-term memory, local LLM, voice wake) remains deferred.

---

## 2. Phase 3.4 Pre-Requisite Security Fixes (Section 2)

| Fix | Scope | Implementation | Verification |
| --- | --- | --- | --- |
| **2.1** | Strict model `tool_calls` completion conditions | Both streaming SSE and non-streaming paths in `OpenAiCompatibleModelProvider` plus defense-in-depth in `AgentRuntime` enforce `finish_reason in {"tool_calls", "function_call"}` when dispatching tools; reject `length`, `content_filter`, `stop`, `null`, unknown/contradictory finish reasons, missing/blank `arguments` (never auto-filled `{}`), invalid/negative `index`, duplicate/conflicting `id`, late `function.name`, and non-JSON-object arguments. | `Phase35StrictToolCallCompletionTest` (`3` JVM tests) + `Phase35RuntimeStrictToolGuardTest` (`2` JVM tests) |
| **2.2** | History provenance & cloud-egress revocation cleanup | Upgraded `paos_sessions.db` to v2 (`MIGRATION_1_2`) recording `providerFingerprint`, `egressGrantKeysCsv`, `usedOneTimeEgress`, `provenanceVersion` (legacy Phase 3.4 rows = `0`), and `redactedByRevocation`. Revoking cloud egress stops active runs, scrubs in-memory context, redacts affected derived + legacy unknown-provenance assistant messages in Room (preserving unrelated history, user messages, and original app DBs), blocks late writes via `revocationEpoch`, and explains retention/cleanup in UI. | `Phase35ProactiveAndPreFixesE2eTest#test1...` + `Phase34ColdRestartHistoryVerifyTest` |
| **2.3** | Voice input lifecycle & stale-callback safety | Added `LifecycleEventObserver` (`ON_PAUSE` / `ON_STOP`) in `MainActivity` to cancel recording/recognition immediately on background; removed silent on-device-to-online fallback in `AndroidSpeechRecognitionEngine`; added `AtomicLong` session generation in `VoiceInputController` dropping late callbacks after cancel/background. | `Phase35VoiceSecurityUnitTest` (`2` JVM tests) |
| **2.4** | History streaming finalization, real errors & deleted tombstones | `stopActiveRun()`, `startNewChat()`, and provider switches immediately finalize `STREAMING` rows; storage errors surface via `HISTORY_STORAGE_ERROR`; `deleted_conversations` tombstone table + `createConversationIfMissing = false` prevents deleted conversations from being recreated by late async writes. | `Phase35ProactiveAndPreFixesE2eTest#test1...` |

---

## 3. Proactive Agent, Scheduler & Security Deliverables (Sections 3–10)

See [`docs/PROACTIVE_AGENT.md`](PROACTIVE_AGENT.md) and [`docs/TASK_SCHEDULER.md`](TASK_SCHEDULER.md) for full architecture and DST specifications.

1. **Single Shared Agent Loop & `RunCoordinator`**:
   - `PhoneAgentApplication` shares ONE `AgentRuntime` and ONE `RunCoordinator` across Manual Chat, Proactive AI tasks, and Local Rule tasks — enforcing at most 1 active Agent-class run, manual chat priority with cancel-background action, foreground chat/draft isolation, and zero infinite queueing.
2. **Deterministic Local Rule Tasks & Read-Only AI Tasks**:
   - `LocalRuleTaskExecutor` supports `UPCOMING_TODOS`, `OVERDUE_TODOS`, `TODAY_SCHEDULE`, and `DAILY_TASK_STATS` strictly via `SecureToolExecutor` -> `PhoneGateway` -> Binder IPC with **zero** cloud HTTP requests.
   - AI tasks invoke `AgentRuntime.executeRun(..., executionPolicy = AgentRunExecutionPolicy(readOnlyOnly = true, allowRemoteDevices = false, allowInteractivePrompts = false, ...))` blocking WRITE, DESTRUCTIVE, remote device, and out-of-scope tools in code.
3. **Encrypted Storage, WorkManager Scheduling & DST Semantics**:
   - `paos_proactive.db` encrypts task titles, instructions, and run summaries via `AndroidKeyStore` AES-256-GCM (verified via raw SQLite byte inspection).
   - `TaskScheduler` schedules unique `OneTimeWorkRequest`s with **ID-only** `Data` payloads + 6h periodic `TaskRecoveryWorker` + `TaskRescheduleReceiver` (`BOOT_COMPLETED`, `TIME_SET`, `TIMEZONE_CHANGED`, `MY_PACKAGE_REPLACED`).
   - `@PrimaryKey occurrenceId` atomic claiming (`INSERT OR IGNORE`) blocks duplicate Worker execution; stale revisions exit cleanly; missed windows (>6h) record `MISSED` without batch catch-up; process-crash `RUNNING` rows recover as `INTERRUPTED`.
4. **Independent Task Authorization, Tasks UI & Privacy-Safe Notifications**:
   - Bottom navigation **Tasks / 任务** tab (`TasksTabScreen.kt`) with 4 preset templates (Morning Briefing, Todo Reminder, Daily Summary, Weekly Plan), explicit Authorization Review dialog, Global Pause switch, Run Now, Edit/Delete, and Run History viewer (`SafeMarkdownText` + `CollapsibleToolStepsCard`).
   - `TaskNotificationManager` checks Android 13+ `POST_NOTIFICATIONS`, posts title + generic status only (`VISIBILITY_PRIVATE`, zero private body text), uses stable `occurrenceId`-derived notification IDs, and deep-links straight to the specific run detail on tap.

---

## 4. Actual Running Bilingual Screenshots (Android API 35 Emulator)

Captured automatically during `./scripts/e2e-verify.sh` after real cold `am force-stop` restarts:

| Simplified Chinese (`zh-CN`) | English (`en`) |
| --- | --- |
| ![Tasks Tab ZH](screenshots/phase3_5/tasks-zh.png) | ![Tasks Tab EN](screenshots/phase3_5/tasks-en.png) |

---

## 5. Executed Commands & Verification Matrix (Section 12)

### 5.1 Commands Executed
```bash
./scripts/build.sh
./scripts/test.sh --jvm-only
./scripts/e2e-verify.sh
```

### 5.2 Acceptance Matrix (`PASS` / `FAIL` / `BLOCKED`)

| Area | Verification Scope | Status | Evidence |
| --- | --- | --- | --- |
| **Sec 2.1–2.4** | All 4 Phase 3.4 pre-requisite security & history/voice fixes | **PASS** | `Phase35StrictToolCallCompletionTest` (`3`), `Phase35RuntimeStrictToolGuardTest` (`2`), `Phase35VoiceSecurityUnitTest` (`2`), `Phase35ProactiveAndPreFixesE2eTest#test1` |
| **Schedule & DST** | `ScheduleCalculator` (ONCE/DAILY/WEEKLY, strict IANA TZ, DST gap skip, DST overlap single earlier offset, missed window, substantive edit re-auth) & `RunCoordinator` | **PASS** | `Phase35ScheduleCalculatorAndCoordinatorTest` (`4` JVM tests) |
| **Read-Only Guard** | Code-enforced blocking of WRITE/DESTRUCTIVE/remote/ungranted tools, task-scoped egress vs foreground chat isolation, mid-run policy revocation | **PASS** | `Phase35ProactiveReadOnlyPolicyTest` (`2` JVM tests) + `Phase35ProactiveAndPreFixesE2eTest#test3` |
| **Scenario B + Real WorkManager** | Real Android `WorkManager` automatic trigger of `ScheduledTaskWorker` -> real Binder `PAOS Todo` query -> `0` HTTP requests -> encrypted `paos_proactive.db` raw audit -> duplicate/stale Worker rejection -> notification permission denied fallback -> notification deep-link | **PASS** | `Phase35ProactiveAndPreFixesE2eTest#test2` |
| **Scenarios A, C, D, E** | AI Morning Briefing, Weekly Plan (0 writes), Background Security Blocking (0 writes), Concurrency skip, Missed window, Global pause, Live permission revocation | **PASS** | `Phase35ProactiveAndPreFixesE2eTest#test3` |
| **Cold Restart & i18n** | Cold `am force-stop` encrypted task/run persistence, bilingual Tasks UI screenshots, `LocalizationResourcesIntegrityTest` (incl. `TasksTabScreen.kt`), `aapt2` zero exact-alarm/battery-exemption & zero Calendar perms, Logcat zero-leak scan | **PASS** | `Phase35ColdRestartProactiveVerifyTest` (`1` E2E test) + `docs/screenshots/phase3_5/` + `.dev-env/logs/e2e-verify-20261208-230744.log` |
| **Full Regression** | All prior Phase 0–3.4 automated tests + new Phase 3.5 tests | **PASS** | `124` JVM/unit + `56` distinct (`58` executed) E2E = **180 distinct / 182 total PASS** (`0` failures, `0` errors, `0` skipped) |
| **Real Device Background / Doze / Reboot** | Physical Android handset long-running WorkManager background scheduling under OEM Doze/battery policies & real hardware reboot recovery | **BLOCKED** | No physical Android handset attached; emulator real WorkManager auto-trigger and `TaskRescheduleReceiver` are verified separately and NOT misrepresented as long-term physical-device battery/reboot proof. |
| **Live Cloud Model** | Real cloud LLM scheduled Morning Briefing / Weekly Plan (user-authorized API key) | **BLOCKED** | No live cloud LLM API key configured in isolated test environment; Mock HTTP E2E is strictly separated. |
| **Physical Phone LAN mTLS** | Physical Android phone Wi-Fi LAN mTLS (Phase 3 Criterion O) | **BLOCKED** | No physical Android handset attached. |
| **Android <= 12 Locale** | Runtime per-app locale persistence on Android 12 and below (`API <= 32`) | **BLOCKED** | Isolated environment hosts Android 15 (API 35) AVD. |

### 5.3 Exact Automated Test Breakdown
- **JVM / Android Unit / Real mTLS / Resource Integrity (`124 / 124 PASS`, `0` failures, `0` errors, `0` skipped)**:
  - `android/agent-core`: `32` (`AgentRuntimeTest` 16 + `SecureToolExecutorTest` 9 + `Phase34StreamingEventsAndBusinessRejectTest` 3 + `Phase35ProactiveReadOnlyPolicyTest` 2 + `Phase35RuntimeStrictToolGuardTest` 2)
  - `android/model-openai-compatible`: `18` (`OpenAiCompatibleModelProviderTest` 9 + `OpenAiStreamingModelTest` 6 + `Phase35StrictToolCallCompletionTest` 3)
  - `transport-https`: `16` (`MutualTlsHttpsIntegrationTest` 8 + `Phase31SecurityClosureMtlsTest` 8)
  - `android/phone-agent`: `16` (`LocalizationResourcesIntegrityTest` 3 + `Phase33UxFixesUnitTest` 3 + `Phase34UiLogicAndVoiceUnitTest` 3 + `Phase35ScheduleCalculatorAndCoordinatorTest` 4 + `Phase35VoiceSecurityUnitTest` 2 + `PhoneAgentUnitTest` 1)
  - `android/apps/calendar`: `9` (`CalendarTimeAndValidationUnitTest` 9)
  - `android/protocol-core`: `7`, `network-core`: `7`, `android/phone-gateway`: `6`, `android/transport-binder`: `5`
  - `desktop-cli`: `2`, `android/apps/todo`: `2`, `desktop-gateway`: `1`, `android/agent-sdk`: `1`, `android/app-locale`: `1`, `android/apps/notes`: `1`
- **Android Emulator Instrumented E2E (`56` distinct / `58` executed, `0` failures, `0` errors)**:
  - All `52` prior Phase 0–3.4 distinct E2E tests (`54` executed) + `3` `Phase35ProactiveAndPreFixesE2eTest` + `1` `Phase35ColdRestartProactiveVerifyTest`.
- **Log File**: `.dev-env/logs/e2e-verify-20261208-230744.log`

---

## 6. Carry-Forward Security & Hardware Gates (Explicitly Tracked)

1. **Phase 3.1 Audit Legacy P1 Remote Security Items (NOT Closed by Phase 3.5 — Mandatory Phase 4 Harness Entry Gates)**:
   - **Legacy grants may bypass full identity binding** (旧版授权可能绕过完整身份绑定).
   - **Unsafe replay after clearing target APP data within the same Gateway session** (Gateway 同一会话中清除目标 APP 数据后的不安全重放).
   - **Certain remote failure responses may be erroneously mapped to success** (部分远程失败响应可能被错误映射为成功).
2. **Pending Live Verifications**: Real physical-device long-term WorkManager / Doze / reboot (`BLOCKED`), Real Cloud Model scheduled runs (`BLOCKED`), Physical Android Phone Wi-Fi LAN mTLS (`BLOCKED`), and Android <= 12 per-app locale runtime persistence (`BLOCKED`).
