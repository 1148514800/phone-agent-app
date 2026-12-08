# PAOS Phase 3.4 (`v0.4.4`) Phone Agent UX Upgrade Acceptance Report

## 1. Executive Summary

- **Base Commit**: `5770dac5015d16e787b1d55e8fd50220061d0371` (Phase 3.3 `v0.4.3`)
- **Versions & Official APKs Delivered**:
  - **PAOS Phone Agent (`com.paos.phoneagent`)**: `v0.4.4` (`versionCode = 9`) — `android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk` (`19M`)
  - **PAOS Calendar (`com.paos.calendar`)**: `v0.1.1` (`versionCode = 2`, offline, zero `INTERNET` & zero system calendar permissions verified via `aapt2`) — `android/apps/calendar/build/outputs/apk/debug/calendar-debug.apk` (`17M`)
  - **PAOS Notes (`com.paos.notes`)**: `v0.1.2` (`versionCode = 3`, unchanged) — `android/apps/notes/build/outputs/apk/debug/notes-debug.apk` (`18M`)
  - **PAOS Todo (`com.paos.todo`)**: `v0.1.1` (`versionCode = 2`, unchanged) — `android/apps/todo/build/outputs/apk/debug/todo-debug.apk` (`18M`)
- **Objective**: Upgrade PAOS Phone Agent daily interaction experience with generic tool business-rejection semantics (`BUSINESS_REJECTED`, `-32009`), OpenAI-compatible SSE streaming, real-time `AgentRunEvent` updates, upgraded Chat UI with safe static Markdown & collapsible tool steps, AndroidKeyStore-encrypted local session history (`paos_sessions.db`), lightweight privacy-respecting voice input, and Phase 3.3 legacy fixes (strict 3-APP E2E, Calendar 1-second precision & edit preservation, accurate Phase 3.1 P1 tracking).
- **Automated Verification Result**: **163 distinct automated tests (165 total test executions) PASSED** (**111** JVM/unit/real-mTLS/resource-integrity tests + **52** distinct / **54** executed Android Emulator E2E instrumentation passes; `0` failures, `0` errors, `0` skipped), plus static `aapt2` Calendar permission audit, raw SQLite ciphertext verification, cold-restart encrypted history verification, bilingual UI screenshots, and Logcat zero-leak audit.
- **Scope Discipline**: No new business APPs added; Phase 4 (Agent-Ailoop, Codex, MCP, remote Harness, local LLM, proactive agent, TTS/wake-word, cloud session sync) remains out of scope.

---

## 2. Key Deliverables Summary

### 2.1 Generic Tool Business Result Semantics (Section 2 — Phase 3.3 P1 Fix)
- Added structured AAP & Device error `BUSINESS_REJECTED` (`-32009`) across `protocol-core`, `network-core`, `phone-gateway`, `transport-https`, `SecureToolExecutor`, and `AgentRuntime` — with **zero Calendar-specific hardcoding** in `AgentRuntime` or `SecureToolExecutor`.
- `CalendarRepository` (`v0.1.1`) throws `BUSINESS_REJECTED` with privacy-safe `METADATA` details (`reason`, `conflicts` without titles, `currentRevision`) on time overlap (`allowOverlap=false`) or stale `expectedRevision` after confirming zero DB mutations.
- `SecureToolExecutor` treats `BUSINESS_REJECTED` as a definite non-write: clears `PendingWriteJournal` and removes pre-dispatch `APPROVED_IN_FLIGHT` remote ledger records, never marking `CONFIRMED_SUCCESS`.
- Even when the user **denies** cloud upload of conflict details, `AgentRuntime` withholds `errorDetails`, sets `writeCommitted = false`, and reports `BUSINESS_REJECTED` (`业务拒绝（未写入）`) — **never** `SUCCESS_EGRESS_DENIED`.
- Notes and Todo remain 100% backward-compatible.

### 2.2 OpenAI-Compatible SSE Streaming & Real-Time Events (Sections 3 & 4)
See [`docs/STREAMING_MODEL.md`](STREAMING_MODEL.md) for complete protocol and event specifications.
- `OpenAiCompatibleModelProvider.completeStream(...)` supports `stream=true`, incremental `delta.content` streaming, `reasoning_content` suppression, multi-chunk `delta.tool_calls` aggregation across multiple tool calls, truncated stream error detection, safe one-time pre-output fallback to non-streaming, and immediate HTTP cancellation (`Stop Generation`) preserving partial text and `OUTCOME_UNKNOWN` write safety.
- `AgentRuntime.events: SharedFlow<AgentRunEvent>` emits 13 real execution lifecycle events filtered by `runId` + `sessionGeneration` and coalesced (~50ms) in `AgentSessionController`.

### 2.3 Chat UI Upgrade, Encrypted Session History & Voice Input (Sections 5, 6 & 7)
See [`docs/SESSION_MANAGEMENT.md`](SESSION_MANAGEMENT.md) for schema, cipher, and voice privacy design.
- **Upgraded Chat UI**: Top bar with History entry, active title, New Chat button, active model status; smart auto-scroll that respects manual upward scrolling; pure static Compose `SafeMarkdownText` (headings, lists, code blocks, basic tables, bold/inline code, Copy action — zero `WebView`/HTML/script/remote fetch); `CollapsibleToolStepsCard` showing real tool steps without fake percentages.
- **Encrypted Local Session Storage (`paos_sessions.db`)**: Room database (`conversations`, `chat_messages`, `tool_execution_summaries`) encrypted with `AndroidKeyStore` AES-256-GCM (`AndroidKeystoreChatCipher`, AAD-bound `enc:v1:...`). Historical sessions open strictly **read-only** without re-injecting old context into `AgentRuntime`; cold restarts transition incomplete `STREAMING` messages to `INTERRUPTED`; deleting one or all conversations never touches `PendingWriteJournal`.
- **Lightweight Voice Input (`VoiceInputController`)**: On-demand `RECORD_AUDIO`, prefers on-device `SpeechRecognizer` (`API 31+`), explicit consent dialog for online speech recognition, graceful unavailable/denied fallback, populates composer input box **only** (never auto-sends), zero saved audio files, zero background listening.

### 2.4 Phase 3.3 Legacy Fixes (Section 8)
- **8.1 Strict 3-APP Joint Planning E2E**: `Phase34SessionHistoryStreamingAndVoiceE2eTest#test1...` verifies real SSE streaming + multi-chunk `tool_calls` across `notes.list` -> `notes.get` (real project body) -> `todo.list` (2 pending todos with different priorities) -> `calendar.list` (existing occupied event) -> 2 non-overlapping `calendar.create` (`allowOverlap=false`) + `notes.create` summary, asserting exact Mock HTTP tool-result payloads, zero auto-completed Todos, and real Room DB persistence across all 3 APPs.
- **8.2 Calendar Time Precision (`v0.1.1`)**: `CalendarTimeUtils.normalizeToSecondPrecision` enforces explicit 1-second precision and rejects sub-second-only intervals (`start == end` after truncation), while `CalendarRepository.updateEvent` and Calendar UI preserve exact `originalStartEpochMs`/`originalEndEpochMs` when editing only title/description.
- **8.3 Accurate Phase 3.1 Audit P1 Tracking**: Corrected `docs/PHASE3_3_REPORT.md` and `docs/ROADMAP.md` to record the exact three Phase 3.1 legacy P1 items carried forward to Phase 4.

---

## 3. Actual Running Bilingual Screenshots (Android API 35 Emulator)

Captured automatically during `./scripts/e2e-verify.sh` after cold `am force-stop` restarts:

| Simplified Chinese (`zh-CN`) | English (`en`) |
| --- | --- |
| ![Phone Agent Phase 3.4 ZH](screenshots/phase3_4/chat-zh.png) | ![Phone Agent Phase 3.4 EN](screenshots/phase3_4/chat-en.png) |

---

## 4. Executed Commands & Verification Matrix

### 4.1 Commands Executed
```bash
./scripts/build.sh
./scripts/test.sh --jvm-only
./scripts/e2e-verify.sh
```

### 4.2 Acceptance Matrix (`PASS` / `FAIL` / `BLOCKED`)

| Area | Verification Scope | Status | Evidence |
| --- | --- | --- | --- |
| **Sec 2** | Generic `BUSINESS_REJECTED` (`-32009`) on Calendar time conflict & stale `expectedRevision`, zero DB write, zero `CONFIRMED_SUCCESS`, denied cloud egress never mislabeled `SUCCESS_EGRESS_DENIED`, Notes/Todo unchanged | **PASS** | `Phase34StreamingEventsAndBusinessRejectTest` (`3` JVM tests) + `CalendarRoomAndToolsTest` (`4` E2E tests) + `Phase34SessionHistoryStreamingAndVoiceE2eTest#test2...` |
| **Sec 3** | OpenAI-compatible SSE `stream=true` (incremental text, `reasoning_content` suppression, multi-chunk & multi-call `tool_calls`, truncated stream error, pre-output non-stream fallback, HTTP cancel) | **PASS** | `OpenAiStreamingModelTest` (`6` JVM tests) + `Phase34SessionHistoryStreamingAndVoiceE2eTest#test1...` |
| **Sec 4** | Real-time `AgentRunEvent` stream (`RunStarted`, `ModelTextDelta`, `ToolApprovalRequired`, `ToolBusinessRejected`, `RunCancelled`, `sessionGeneration`/`runId` isolation) | **PASS** | `Phase34StreamingEventsAndBusinessRejectTest` + `Phase34SessionHistoryStreamingAndVoiceE2eTest` |
| **Sec 5** | Chat UI upgrade (top bar, smart auto-scroll, pure static `SafeMarkdownText`, Copy button, `CollapsibleToolStepsCard`, localized status badges) | **PASS** | `Phase34UiLogicAndVoiceUnitTest` (`3` JVM tests) + `LocalizationResourcesIntegrityTest` (`3` JVM tests) + `Phase34SessionHistoryStreamingAndVoiceE2eTest` + `docs/screenshots/phase3_4/` |
| **Sec 6** | Encrypted `paos_sessions.db` (AndroidKeyStore AES-256-GCM AAD ciphertext audit in raw SQLite, zero plaintext/API key leak, read-only history, rename/delete/clear, cold-restart `am force-stop` persistence, `PendingWriteJournal` untouched) | **PASS** | `Phase34SessionHistoryStreamingAndVoiceE2eTest#test2...` + `Phase34ColdRestartHistoryVerifyTest` (`1` E2E test) |
| **Sec 7** | Lightweight voice input (`RECORD_AUDIO` denied/unavailable graceful fallback, online speech consent gate, composer-only population without auto-send, cancel, zero audio files) | **PASS** | `Phase34UiLogicAndVoiceUnitTest` + `Phase34SessionHistoryStreamingAndVoiceE2eTest#test3...` |
| **Sec 8.1** | Strict 3-APP joint planning E2E over real SSE streaming + real Binder IPC verifying real Note body read, 2 Todos untouched, 2 non-overlapping Calendar events + summary Note | **PASS** | `Phase34SessionHistoryStreamingAndVoiceE2eTest#test1...` |
| **Sec 8.2** | Calendar `v0.1.1` 1-second precision enforcement, sub-second interval rejection, title-only edit timestamp preservation | **PASS** | `CalendarTimeAndValidationUnitTest` (`9` JVM tests) + `CalendarRoomAndToolsTest#test4...` |
| **Sec 8.3 & 9–11** | Full regression of all Phase 0–3.3 tests, `aapt2` Calendar zero-permission check, Logcat zero-leak scan, bilingual resources & documentation | **PASS** | `111` JVM/unit + `52` distinct (`54` executed) E2E = **163 distinct / 165 total PASS** (`.dev-env/logs/e2e-verify-20261208-212808.log`) |
| **Live Cloud** | Real Cloud Model SSE streaming & live 3-APP planning (user-authorized API key) | **BLOCKED** | No live cloud LLM API key configured in isolated test environment; Mock HTTP SSE E2E is strictly separated and NOT reported as real cloud model verification. |
| **Physical Phone** | Physical Android phone Wi-Fi LAN mTLS verification (Phase 3 Criterion O) | **BLOCKED** | No physical Android handset attached; emulator loopback/adb-forward mTLS remains verified separately. |
| **Android <= 12** | Runtime per-app locale persistence on Android 12 and below (`API <= 32`) | **BLOCKED** | Isolated environment hosts Android 15 (API 35) AVD; `AppLocalesMetadataHolderService` wiring is verified statically by `LocalizationResourcesIntegrityTest`. |

### 4.3 Exact Automated Test Breakdown
- **JVM / Android Unit / Real mTLS / Resource Integrity (`111 / 111 PASS`, `0` failures, `0` errors, `0` skipped)**:
  - `android/agent-core`: `28` (`AgentRuntimeTest` 16 + `SecureToolExecutorTest` 9 + `Phase34StreamingEventsAndBusinessRejectTest` 3)
  - `transport-https`: `16` (`MutualTlsHttpsIntegrationTest` 8 + `Phase31SecurityClosureMtlsTest` 8)
  - `android/model-openai-compatible`: `15` (`OpenAiCompatibleModelProviderTest` 9 + `OpenAiStreamingModelTest` 6)
  - `android/phone-agent`: `10` (`LocalizationResourcesIntegrityTest` 3 + `Phase33UxFixesUnitTest` 3 + `Phase34UiLogicAndVoiceUnitTest` 3 + `PhoneAgentUnitTest` 1)
  - `android/apps/calendar`: `9` (`CalendarTimeAndValidationUnitTest` 9)
  - `android/protocol-core`: `7`
  - `network-core`: `7`
  - `android/phone-gateway`: `6`
  - `android/transport-binder`: `5` (`BinderConstantsTest` 1 + `BoundedIpcExecutorTest` 4)
  - `desktop-cli`: `2`, `android/apps/todo`: `2`, `desktop-gateway`: `1`, `android/agent-sdk`: `1`, `android/app-locale`: `1`, `android/apps/notes`: `1`
- **Android Emulator Instrumented E2E (`52` distinct / `54` executed, `0` failures, `0` errors)**:
  - `CalendarRoomAndToolsTest` (`4`), `CalendarUiAndLocalizationE2eTest` (`1` distinct / `2` executed), `CalendarUninstallResilienceE2eTest` (`1`), `NotesLocalizationE2eTest` (`1`), `NotesRoomTransactionTest` (`1`), `NotesUiComposeTest` (`1`), `Phase1AgentE2eUiTest` (`4`), `Phase2MultiAppE2eTest` (`3`), `Phase2PreHardeningRestartTest` (`2`), `Phase32LocalizationE2eTest` (`2`), `Phase33CalendarAndTriAppE2eTest` (`4`), `Phase34ColdRestartHistoryVerifyTest` (`1`), `Phase34SessionHistoryStreamingAndVoiceE2eTest` (`3`), `Phase3CrossDeviceE2eTest` (`3`), `PhoneAgentE2eBinderTest` (`2` distinct / `3` executed), `PhoneAgentLifecycleE2eTest` (`8`), `PhoneAgentUiAndPersistenceTest` (`3`), `SameSignedCallerSecurityTest` (`1`), `TodoLocalizationE2eTest` (`1`), `TodoRoomAndToolsTest` (`2`), `TodoUiComposeTest` (`1`), `UntrustedCallerSecurityTest` (`3`).
- **Log File**: `.dev-env/logs/e2e-verify-20261208-212808.log`

---

## 5. Carry-Forward Security & Hardware Gates (Explicitly Tracked)

1. **Phase 3.1 Audit Legacy P1 Security Items (NOT Closed by Phase 3.4 — Mandatory Phase 4 Harness Entry Gates)**:
   - **Legacy grants may bypass full identity binding** (旧版授权可能绕过完整身份绑定).
   - **Unsafe replay after clearing target APP data within the same Gateway session** (Gateway 同一会话中清除目标 APP 数据后的不安全重放).
   - **Certain remote failure responses may be erroneously mapped to success** (部分远程失败响应可能被错误映射为成功).
2. **Pending Live Verifications**: Real Cloud Model SSE & 3-APP live verification (`BLOCKED`), Physical Android Phone Wi-Fi LAN (`BLOCKED`), and Android <= 12 per-app locale runtime persistence (`BLOCKED`).
