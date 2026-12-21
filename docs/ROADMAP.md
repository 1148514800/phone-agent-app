# Personal Agent OS (PAOS) — Phased Development Roadmap

## Phase 0 (`v0.1.0`) & Phase 0.1 (`v0.1.1`) — COMPLETED & APPROVED
Local Android capability infrastructure:
- AAP v0.1 JSON-RPC 2.0 protocol specification, schema validator, and cross-language conformance vectors (`protocol/`, `tests/conformance/`, `android/protocol-core`).
- Bounded Binder/AIDL transport (`transport-binder`), reusable `agent-sdk`, and `phone-gateway` with `TrustedAppIdentity` pinning, default-deny persisted permissions, and metadata-only call history.
- Independent `Phone Agent` APK and offline `Notes` APK (Room DB + atomic write idempotency).
- Reproducible isolated macOS project environment (`scripts/`).

---

## Phase 1 (`v0.2.0`) & Phase 1.1 (`v0.2.1`) — COMPLETED & APPROVED

Goal: Upgrade Phone Agent into a natural-language, multi-turn tool-calling mobile AI agent with strict security, write confirmation, write-cancellation/idempotency safety, unified data classification, and cross-provider/revocation privacy isolation.

- Pure-JVM `android/agent-core` (`AgentRuntime`, `ModelProvider`, narrow `AgentToolExecutor`, `ToolRegistry`, bound `ApprovalGate`, unified `DataClassification` egress policy, atomic Tool Calling context trimming, unresolved-write pause & same-key safe retry, `PendingWriteJournal`).
- Pure-JVM `android/model-openai-compatible` HTTPS Chat Completions adapter with Native Tool Calling, HTTP redirect blocking (`3xx`), case-preserving URL normalization, and 3-stage `testConnection()`.
- AndroidKeyStore AES-256-GCM path-case-preserving URL-bound API key storage & in-app model configuration UI.
- Chat-first Material 3 UI (`Chat` / `Apps` / `Settings` + isolated `AdvancedDebugConsole`) with `sessionGeneration` late-response guard and automatic session isolation on provider switch or cloud egress revocation.
- Minimal backward-compatible `outputDataClassification` declaration in `Notes` (`v0.1.1`, still zero `INTERNET`).
- **Gate Status**: **65 / 65 automated tests PASS** (`44` JVM/Mock-HTTP + `21` Android Binder/UI) + **Real Cloud Model Multi-Note E2E (`v0.2.1`) PASS** + Logcat zero-leak scan PASS. **Approved and ready to enter Phase 2.**

---

## Phase 2 (`v0.3.0`) — COMPLETED & APPROVED

Goal: Validate true multi-APP extensibility and cross-APP Agent collaboration (`Notes <-> Todo`) with zero app-specific hardcoding in `AgentRuntime` or `PhoneGateway`, plus Phase 1.1 P1 pre-hardening.

- P1 pre-hardening: durable post-restart `PendingWriteJournal` write blocking (`am force-stop` verified), pre-dispatch vs. post-dispatch Binder failure uncertainty (`DeadObjectException` commit-then-crash verified), pre-egress local write confirmation recording, and live tool definition consistency checks.
- Independent offline **PAOS Todo** APK (`com.paos.todo` / `paos.todo`, private `paos_todo.db`, standalone Compose UI, 4 AAP tools with strict `DataClassification` & atomic idempotency).
- Generic multi-APP discovery, per-APP permission & cloud egress isolation, generic `AgentSystemPrompt` (`v1.1.0`), and [`docs/APP_DEVELOPMENT_GUIDE.md`](APP_DEVELOPMENT_GUIDE.md).
- **Gate Status**: **16 / 16 Criteria PASS** (`78 / 78` automated tests + user-verified real cloud model Criterion O cross-APP collaboration + Logcat zero-leak scan). **Approved and ready to enter Phase 3.**

---

## Phase 3 (`v0.4.0`) & Phase 3.1 (`v0.4.1` Security Closure) — SECURITY CLOSURE COMPLETE (Criterion O Physical Phone Still Pending)

Goal: Establish secure bidirectional LAN interconnect between Mac and Android using unified AAP v0.1, mutual TLS (mTLS) pinned-certificate device pairing, a unified `SecureToolExecutor`, Desktop Gateway, Mac CLI, Phone Gateway network service, and Devices UI — followed by Phase 3.1 remote security hardening before Phase 4 Harness integration.

- Phase 3 (`v0.4.0`): unified `SecureToolExecutor` across Phone Agent, Manual Debug Console, Paired Mac RPC, and Safe Retry; Notes free-text tools unified under `private_content`; Todo transactional conditional completion fix; new `:network-core`, `:transport-https`, `:desktop-gateway`, `:desktop-cli` pure-JVM modules; Android `AndroidKeyStore` EC P-256 identity, `PhoneNetworkServer`, **Devices** tab, and shared cross-tab approval/egress modals.
- Phase 3.1 (`v0.4.1` Security Closure): 5-stage live remote authorization & targeted undispatched approval cancellation inside `SecureToolExecutor`; TCP client-disconnect watcher; separated `executionSucceeded` vs. `egressStatus` (`SUCCESS_EGRESS_DENIED`); cross-process `AtomicLockedFile` trust/permission stores + ephemeral `DeviceConnectionTelemetry`; collision-free 192-bit SHA-256 `r2-...` idempotency keys + privacy-safe `RemoteOperationLedger` + `IdempotencyRecordPresence` replay guards; CLI `ToolDescriptor.sideEffect` & strict client response/schema validation; `PhoneNetworkForegroundService` & bounded concurrent discovery (`2.5 s`).
- **Gate Status**: **117 / 117 automated tests PASS** (`83` JVM/unit/real-mTLS + `34` Android Emulator E2E + Logcat zero-leak scan) + user-verified real cloud model **Criterion P** PASS (`2026-12-02`); **Criterion O** (physical Android Wi-Fi LAN) remains **`BLOCKED`** pending physical phone hardware (see [`docs/PHASE3_REPORT.md`](PHASE3_REPORT.md) and [`docs/PHASE3_1_REPORT.md`](PHASE3_1_REPORT.md)).

---

## Phase 3.2 (`v0.4.2`) — Multi-Language Support (Simplified Chinese & English) — COMPLETED

Goal: Deliver complete, natural Simplified Chinese (`zh-CN`) and English (`en`, default/fallback) interfaces with independent per-app language switching (**Follow System / 简体中文 / English**) across **PAOS Phone Agent (`v0.4.2`)**, **PAOS Notes (`v0.1.2`)**, and **PAOS Todo (`v0.1.1`)** without modifying AAP v0.1 protocols, DB enums, or Phase 3.1 security boundaries.

- Shared lightweight `:android:app-locale` module built on official AndroidX `AppCompatDelegate.setApplicationLocales` / `LocaleListCompat`, `locales_config.xml`, and `AppLocalesMetadataHolderService` (`autoStoreLocales="true"`).
- Complete UI-layer localization across all screens, security/approval/egress modals, and `PhoneNetworkForegroundService` notifications; verified in-flight approval continuity and zero duplicate writes across live language switches.
- **Gate Status**: **125 / 125 automated tests PASS** (`87` JVM/unit/mTLS/integrity + `38` Android Emulator E2E + cold-restart 3-APP independent locale verification + 6 bilingual screenshots + Logcat zero-leak audit). Android 12 and below runtime persistence (`API <= 32`) and physical-phone Wi-Fi LAN (Criterion O) remain **`BLOCKED`** pending respective hardware/AVD; Phase 3.1 audit P1 items remain tracked for future remote Harness integration (see [`docs/LOCALIZATION.md`](LOCALIZATION.md) and [`docs/PHASE3_2_REPORT.md`](PHASE3_2_REPORT.md)).

---

## Phase 3.3 (`v0.4.3`) — Independent Calendar APP & Three-APP Personal Task Management — COMPLETED

Goal: Deliver an independent, offline **PAOS Calendar** APP (`com.paos.calendar` / `paos.calendar`, `v0.1.0`), validate three-APP personal task collaboration (**Notes + Todo + Calendar**) through the generic `PhoneGateway` & `AgentRuntime`, and close the 3 Phase 3.2 UX follow-up items.

- Independent offline **PAOS Calendar** APK (`android/apps/calendar`, zero `INTERNET` and zero system calendar permissions, private `paos_calendar.db`, Compose Material 3 Month View + native pickers + day-1 `zh-CN`/`en` localization via `:android:app-locale`).
- 4 AAP v0.1 tools (`calendar.list`, `calendar.get`, `calendar.create`, `calendar.update`) with strict ISO-8601 UTC offset & IANA timezone validation, explicit DST gap/overlap rejection, half-open `[startAt, endAt)` interval overlap checks, optimistic `expectedRevision` locking, serialized transactional writes, idempotency-first replay, and privacy-safe `METADATA` write receipts.
- Minimal generic device date/time/IANA timezone context in `AgentSystemPrompt` (`v1.2.1`) with zero Calendar-specific hardcoding; Calendar remote Mac permissions remain default-OFF.
- Phase 3.2 UX fixes: `SUCCESS_EGRESS_DENIED` display priority (10.1), Settings draft preservation + RAM-only `TransientApiKeyDraftStore` across language switches (10.2), and in-place `PhoneNetworkForegroundService` notification localization without restarting `PhoneNetworkServer` (10.3).
- **Gate Status**: **147 distinct / 148 total automated test executions PASS** (`99` JVM/unit/real-mTLS/integrity + `48` distinct / `49` executed Android Emulator E2E + static `aapt2` audit + Calendar bilingual cold-restart screenshots + Logcat zero-leak audit). Real Cloud Model Scenario C, Physical Android Phone Wi-Fi LAN (Criterion O), and Android <= 12 persistence remain **`BLOCKED`** pending live API key / hardware; Phase 3.1 audit P1 items remain tracked prior to Phase 4 Harness integration (see [`docs/CALENDAR_APP.md`](CALENDAR_APP.md) and [`docs/PHASE3_3_REPORT.md`](PHASE3_3_REPORT.md)).

---

## Phase 3.4 (`v0.4.4`) — Phone Agent Interaction Experience Upgrade — COMPLETED

Goal: Upgrade Phone Agent's daily chat UX with generic business-rejection semantics, OpenAI-compatible SSE streaming, real-time execution events, encrypted local session history, safe static Markdown, lightweight voice input, and Phase 3.3 legacy fixes.

- **Generic Tool Business Result Semantics (`BUSINESS_REJECTED`, `-32009`)**: Added across `protocol-core`, `network-core`, `phone-gateway`, `transport-https`, `SecureToolExecutor`, and `AgentRuntime` with zero Calendar hardcoding. Calendar (`v0.1.1`) rejects time conflicts (`allowOverlap=false`) and stale `expectedRevision` with zero DB mutation; `SecureToolExecutor` never records `CONFIRMED_SUCCESS`; denied cloud egress on conflict metadata remains `BUSINESS_REJECTED` (never `SUCCESS_EGRESS_DENIED`).
- **SSE Streaming & Real-Time Events**: `OpenAiCompatibleModelProvider.completeStream(...)` (`stream=true`, incremental text, `reasoning_content` suppression, multi-chunk `tool_calls` aggregation, safe pre-output fallback, immediate HTTP cancel) and `AgentRuntime.events: SharedFlow<AgentRunEvent>`.
- **Chat UI, Encrypted History & Voice Input**: Upgraded Chat top bar, smart auto-scroll, pure static `SafeMarkdownText`, `CollapsibleToolStepsCard`, AndroidKeyStore AES-256-GCM encrypted `paos_sessions.db` (read-only history, cold-restart `INTERRUPTED`, `PendingWriteJournal` isolation), and on-device-first `VoiceInputController` (explicit online consent, composer-only, never auto-sends).
- **Phase 3.3 Legacy Fixes**: Strict 3-APP joint planning SSE E2E, Calendar `v0.1.1` explicit 1-second precision & title-only edit timestamp preservation, and accurate Phase 3.1 audit P1 tracking.
- **Gate Status**: **163 distinct / 165 total automated test executions PASS** (`111` JVM/unit/real-mTLS/integrity + `52` distinct / `54` executed Android Emulator E2E + raw SQLite ciphertext audit + cold-restart history check + bilingual screenshots + Logcat zero-leak audit). Real Cloud Model SSE & 3-APP live check, Physical Android Phone Wi-Fi LAN (Criterion O), and Android <= 12 persistence remain **`BLOCKED`** pending live API key / hardware (see [`docs/STREAMING_MODEL.md`](STREAMING_MODEL.md), [`docs/SESSION_MANAGEMENT.md`](SESSION_MANAGEMENT.md), and [`docs/PHASE3_4_REPORT.md`](PHASE3_4_REPORT.md)).

---

## Phase 3.5 (`v0.4.5`) — Scheduled Tasks & Proactive Agent — COMPLETED

Goal: Close Phase 3.4 security/lifecycle pre-fixes and deliver user-configured proactive scheduled tasks (deterministic Local Rule tasks + read-only AI Analysis tasks) using AndroidX WorkManager, unified `RunCoordinator`, independent task authorization, encrypted persistence, and privacy-safe notifications.

- **Phase 3.4 Security Pre-Fixes**: Strict `tool_calls` completion validation (`finish_reason` + non-blank JSON object `arguments` + valid `index`/unique `id` across both streaming and non-streaming + `AgentRuntime`); `paos_sessions.db` v2 provenance tracking & automatic derived/legacy history redaction on cloud-egress revocation; `VoiceInputController` background lifecycle cancellation + generation stale-callback guard + zero silent online fallback; `STREAMING` finalization + `deleted_conversations` tombstones.
- **Proactive Task System**: Single shared `AgentRuntime` constrained by `AgentRunExecutionPolicy` (`readOnlyOnly = true`, `allowRemoteDevices = false`, `allowInteractivePrompts = false`, pinned tool hashes, task-scoped cloud egress), unified `RunCoordinator` (manual chat priority), `LocalRuleTaskExecutor` (zero model calls), `ScheduleCalculator` (strict IANA/DST gap skip & overlap earlier-offset), WorkManager `TaskScheduler` + `ScheduledTaskWorker` + `TaskRescheduleReceiver`, encrypted `paos_proactive.db` with atomic `occurrenceId` claiming, **Tasks / 任务** bottom tab with 4 preset templates & authorization review, and `TaskNotificationManager` (title + generic status only).
- **Gate Status**: **180 distinct / 182 total automated test executions PASS** (`124` JVM/unit/real-mTLS/integrity + `56` distinct / `58` executed Android Emulator E2E including real Android WorkManager auto-trigger, raw SQLite ciphertext audit, cold-restart persistence, bilingual screenshots, static `aapt2` audits, and Logcat zero-leak audit). Real physical-device long-term WorkManager/Doze/reboot, Real Cloud Model live runs, Physical Android Phone Wi-Fi LAN (Criterion O), and Android <= 12 persistence remain **`BLOCKED`** pending hardware/API key (see [`docs/PROACTIVE_AGENT.md`](PROACTIVE_AGENT.md), [`docs/TASK_SCHEDULER.md`](TASK_SCHEDULER.md), and [`docs/PHASE3_5_REPORT.md`](PHASE3_5_REPORT.md)).

---

## Phase 3.6 (`v0.4.6`) — Long-Term Memory & Personal Knowledge System — COMPLETED

Goal: Close all Phase 3.5 scheduling/revocation pre-fixes and build an independent, encrypted, user-confirmed, independently authorized Long-Term Memory Engine (`:android:memory-core` + `paos_memory.db`) without vector DBs, embeddings, or background unsupervised extraction.

- **Phase 3.5 Pre-Fixes**: `ProactiveDao.@Upsert` preserving run history & `occurrenceId` dedup across task edits; `TOO_EARLY` refusal + transactional atomic claim + conditional schedule updates preventing stale workers from overwriting pauses/edits; WorkManager `paos_occ_<occurrenceId>` reconciliation preserving valid enqueued/running workers + `NonCancellable` cleanup & startup cutoff isolation; immediate redaction of in-flight `STREAMING` placeholders on authorization revocation (zero partial text residue); paginated `LocalRuleTaskExecutor` (`PARTIAL` on truncation), `allowCloudPrivate = false` default, `RunCoordinator` lock on safe retry, and post-persistence notification delivery.
- **Long-Term Memory Engine**: Pure-JVM `:android:memory-core` (`MemoryModels`, `MemorySecretGuard`, `MemoryExtractor`, `DeterministicLocalMemoryRetriever`, `MemoryPolicy`, `MemoryContextBuilder`, `MemoryLifecycleManager`); encrypted Room `paos_memory.db` (`AndroidKeyStore` AES-256-GCM per-field AADs, zero plaintext FTS index, `deleted_memories` tombstones); formal Room migrations `paos_sessions.db` `MIGRATION_2_3` & `paos_proactive.db` `MIGRATION_1_2` for `memoryProvenanceCsv`; strict separation of local, foreground-cloud, and background-task memory grants (default DENY); Settings -> **Long-Term Memory / 长期记忆** UI, Chat `"Save as Memory"` + expandable `"Used N relevant memories"` badge, and AI task memory selector.
- **Gate Status**: **199 distinct / 201 total automated test executions PASS** (`137` JVM/unit/real-mTLS/integrity + `62` distinct / `64` executed Android Emulator E2E including real WorkManager personalized AI briefing, memory prompt-injection defense, raw SQLite `paos_memory.db` ciphertext audit, cold-restart verification, bilingual screenshots, and Logcat zero-leak audit). Real Cloud Model live runs, Physical Android Phone (Criterion O / OEM Doze / reboot), and Android <= 12 persistence remain **`BLOCKED`** pending hardware/API key; the three Phase 3.1 audit P1 remote security items remain explicitly open for Phase 4 (see [`docs/MEMORY_ENGINE.md`](MEMORY_ENGINE.md), [`docs/MEMORY_POLICY.md`](MEMORY_POLICY.md), and [`docs/PHASE3_6_REPORT.md`](PHASE3_6_REPORT.md)).

---

## Phase 3.7 (`v0.4.7`) — On-Device LLM & Hybrid Intelligence — CONDITIONAL PASS (Automated Emulator & Real Model Suite 100% PASS)

Goal: Integrate a real on-device LLM inference backend (**Google LiteRT-LM `0.8.0`** + **`Qwen2.5-1.5B-Instruct`**) and a deterministic 3-tier **`HybridModelRouter`** (`Rule-based` -> `On-device LLM` -> `Cloud LLM`) into PAOS's existing `AgentRuntime` and `SecureToolExecutor` without bundling weights in the APK or weakening security boundaries.

- **Real On-Device Runtime**: Pluggable `LocalInferenceEngine` + `LiteRtLmInferenceEngine` (`Session.generateContentStream` + `cancelProcess`), `LocalModelManager` (Android SAF import into `filesDir/local_models/`, disk/extension/magic/SHA-256 validation, single-queue serialization, `onTrimMemory` unloading, corrupt-file resilience), and `LiteRtLocalModelProvider` (`ModelProviderKind.LOCAL`, `ToolCallingSupport.STRUCTURED_JSON`, `supportsWriteTools = false`).
- **Hybrid Model Router & Safety**: Pure-JVM `HybridModelRouter` supporting `CLOUD` (default), `LOCAL` (strictly offline, zero cloud fallback), `AUTO`, and `LOCAL_FIRST` (explicitly authorized cloud fallback); `evaluateFallbackAfterLocalFailure` blocking cloud replay after any side effect, uncertain write, or visible output; strict `LOCAL` mode respected by `ProactiveTaskEngine` (`STRICT_LOCAL_BACKGROUND_DEFERRED`).
- **UI & i18n**: Bilingual (`zh-CN`/`en`) Settings Model Running Mode selector, On-Device Local Model management card (`Import / Load / Unload / Test / Delete` + Advanced Settings), and Chat offline/hybrid banners + per-message source badges (`Local Rule` / `Local AI` / `Cloud AI`).
- **Gate Status**: **`CONDITIONAL PASS`** — **210 distinct / 212 total automated test executions PASS** (`144` JVM/unit/real-mTLS/integrity + `66` distinct / `68` executed Android Emulator E2E). Physical Android Phone hardware testing (Criterion O / mobile GPU / thermal), live Cloud API runs, and Android <= 12 persistence remain **`BLOCKED`**; the three Phase 3.1 audit P1 remote security items remain explicitly open for Phase 4 (see [`docs/ON_DEVICE_LLM.md`](ON_DEVICE_LLM.md), [`docs/HYBRID_ROUTER.md`](HYBRID_ROUTER.md), and [`docs/PHASE3_7_REPORT.md`](PHASE3_7_REPORT.md)).

---

## Phase 3.7.1 (`v0.4.7.1`) — Hybrid Intelligence Security & Stability Closure — CONDITIONAL PASS (Automated Emulator, Real 3-APP Tool Calling & Genuine OS Offline 100% PASS)

Goal: Close all P1 security and P2 stability/accuracy audit findings from Phase 3.7 without introducing unrelated features.

- **P1-01 Unified `ModelRoutingPolicy`**: Decoupled suitability (`HybridModelRouter`) from permission (`ModelRoutingPolicy` / `PolicyEnforcingCloudModelProvider` + HTTP pre-flight gate), enforcing consistent `CLOUD` / `LOCAL` / `AUTO` / `LOCAL_FIRST` cloud-egress boundaries across foreground chat, local->cloud fallback, background proactive AI tasks (`LOCAL_FIRST_BACKGROUND_CLOUD_NOT_AUTHORIZED` when fallback is disabled), and cloud connection tests.
- **P1-02 Live Authorization Revision & Runtime Revocation**: Added monotonic authorization `revision` + synchronized gate + socket-level `cancelActiveRequest()` across `OpenAiCompatibleModelProvider`, `AgentSessionController`, `AgentRuntime`, and `ProactiveTaskEngine`; live re-checks run before every cloud request, after async memory/egress confirmation, on post-failure fallback (never using stale start-of-run snapshots), and before every multi-turn cloud step.
- **P2 Stability & Accuracy Hardening**:
  - Unified manual/auto loading (`ensureLoadedLocked`) in `LocalModelManager` (never stuck in `LOADING`), partial native cleanup, retry after failure, config-drift detection (`requiresReload` + `reloadModel()`), and generation-scoped cancellation.
  - Upgraded `HybridModelRouter` structured feature extraction covering delete/cancel/clear/reschedule/multi-app-read/analysis/elliptical follow-ups and strict `LOCAL_WRITE_UNSUPPORTED` refusal.
  - Added 6-tier priority `LocalContextBudgetManager` preserving essential system rules, current user prompt, atomic tool pairs + `[UNTRUSTED_APP_DATA]` tags, authorized memory, and reserved output tokens.
  - Improved on-device tool calling with domain candidate filtering, schema format/enum/ISO hints, and bounded validation-error retries — achieving **`Notes 2/2`, `Todo 2/2`, `Calendar 2/2` (`6/6`, `cloudHits == 0`)** on real `Qwen2.5-1.5B-Instruct`.
  - Transactional model file import with `.importing` staging, `.backup` preservation/rollback, synchronous metadata `commit()`, startup crash recovery, and explicit distinction between local fingerprint vs. expected SHA-256 verification.
  - Honest performance metrics separating `streamedChunks` (`chunks/s`), conservative `estimatedTokens`, and `actualTokens = null` for LiteRT-LM `0.8.0` `Session`.
- **Gate Status**: **`CONDITIONAL PASS`** — **222 distinct / 224 total automated test executions PASS** (`153` JVM/unit/real-HTTP-trap/concurrency + `69` distinct / `71` executed Android Emulator E2E including genuine OS-level `svc wifi disable` + `svc data disable` offline verification without `testNetworkAvailableOverride`, and Logcat zero-leak audit). Physical Android phone verification, live third-party Cloud API credentials, Android <= 12 locale persistence, and the 3 carried-forward Phase 3.1 remote P1 security gates remain explicitly open (see [`docs/PHASE3_7_1_REPORT.md`](PHASE3_7_1_REPORT.md)).

---

## Phase 3.7.2 (`v0.4.7.2`) — Request-Level Authorization & Transaction Safety Final Closure — CONDITIONAL PASS (Automated Concurrency, Crash Recovery, Real 3-APP Tool Regression & Genuine OS Offline 100% PASS)

Goal: Close the remaining check-vs-send TOCTOU race, retroactive cloud privilege expansion, API-key-only rotation invalidation, and same-size model import crash window identified in Phase 3.7.1 review.

- **P1-01 Linearized `CloudRequestPermit`**: Replaced loose pre-flight gates with a coordinated request-level permit lifecycle (`DENIED` / `REGISTERED` / `IN_FLIGHT` / `CANCELLED` / `COMPLETED`) binding Request ID, Run/Task ID, origin, task ceiling, policy revision, provider fingerprint, and credential revision. Under a fast in-memory lock (`stateLock`, never held across blocking socket I/O), `tryEnterNetworkSend()` serves as the exact linearization point immediately before `conn.outputStream` write across `complete`, `completeStream` (+ non-streaming fallback), and two-stage `testConnection`.
- **P1-02 Immutable `TaskAuthorizationContext` & Sticky Revocation**: Task creation captures an immutable maximum cloud/fallback ceiling (`TaskAuthorizationHandle`); runtime policy updates can only restrict or permanently revoke an existing task — never retroactively grant cloud access to a task created under `LOCAL` or unauthorized `LOCAL_FIRST`, and never resurrect a previously revoked task if cloud mode is later re-enabled.
- **P2-1 Independent Opaque `credentialRevision`**: `KeystoreSecretStore` persists an opaque monotonic `credentialRevision` (zero plaintext or reversible key material exposed in task auth, logs, UI, or reports) incremented on every save, replace, re-bind, or clear and synchronized to `DefaultModelRoutingPolicy`, immediately invalidating prior tasks and permits on API-key-only rotation.
- **P2-2 Immutable Versioned Model Files & Authoritative Crash Recovery**: `LocalModelManager` imports verified models into unique immutable formal filenames (`<base>_<shaPrefix>_<nonce>.<ext>`) and atomically commits metadata via synchronous `SharedPreferences.commit()` before deleting obsolete files; startup recovery uses committed metadata + exact size + header + full SHA-256 (including legacy `v0.4.7.1` `.backup` recovery on same-size/different-SHA-256 crashes, marking unprovable consistency as `FAILED` instead of loading the wrong file).
- **Deterministic Concurrency & Real Model Regression**: Added `CountDownLatch`/`CyclicBarrier` concurrency suite (`Scenarios A–I`, zero permit leaks, multi-task isolation) + all 10 crash-recovery tests + real `Qwen2.5-1.5B-Instruct` Fixed Benchmark (`6/6`, exact seeded markers `6/6`) vs. Open-Ended Natural Language (`2/3`, exact seeded markers `2/3`, conservative router refusal on `"我今天下午有什么安排吗？"`, `cloudHits == 0`).
- **Gate Status**: **`CONDITIONAL PASS`** — **234 distinct / 236 total automated test executions PASS** (`163` JVM + `71` distinct / `73` executed Android Emulator E2E + Logcat zero-leak audit). Physical Android phone verification, live third-party Cloud API credentials, Android <= 12 locale persistence, and the 3 carried-forward Phase 3.1 remote P1 security gates remain explicitly open (see [`docs/PHASE3_7_2_REPORT.md`](PHASE3_7_2_REPORT.md)).

---

## Phase 3.8 (`v0.4.8`) — Mobile Productization & Legacy Security Closure — CONDITIONAL PASS (All Security Gates Closed & 247 Distinct / 249 Executed Tests PASS)

Goal: Close all remaining pre-Phase-4 security gates (atomic API key + `credentialRevision` snapshot consistency, all three carried-forward Phase 3.1 remote execution P1 issues, and `LocalModelManager` backup/commit consistency) and unify Phone Agent into an everyday 5-tab mobile product without merging independent APPs or weakening security boundaries.

- **P0 Pre-Requisite Security Closure**:
  - **Atomic Credential Snapshot Consistency**: Bound `(apiKey, boundBaseUrl, credentialRevision)` as a single atomic snapshot in `KeystoreSecretStore` + `ModelConfigStore` + `OpenAiCompatibleModelProvider`, linked directly to `DefaultModelRoutingPolicy`'s live credential revision provider so old tasks can never read rotated keys even between key save and policy update, with fail-closed permit cancellation on persistence failure.
  - **Phase 3.1 Remote P1 Problem A (CLOSED)**: Removed all legacy string-set grant fallbacks in `DevicePermissionStore`; all remote tool & egress grants now require `grantSchemaVersion >= 2` binding `peerDeviceId`, full 64-hex `peerCertSha256`, `targetDeviceId`, `targetAppScopeKey`, `appId`, `toolName`/`classification`, `toolDefinitionHash`, and `protocolVersion`. Legacy grants default-deny and can be inspected/cleaned in the Unified Permission Center.
  - **Phase 3.1 Remote P1 Problem B (CLOSED)**: `AgentAapService` persists a private per-APP `instanceGeneration` UUID (reset atomically on `pm clear`/reinstall), exposed via `app/describe` and queried live by `PhoneGateway.queryLiveAppInstanceGeneration(appId)`. `SecureToolExecutor` binds `appInstanceGeneration` in `RemoteOperationLedger` and `PendingWriteJournal` and blocks unsafe same-session replay after APP data clear (`APP_INSTANCE_CHANGED`).
  - **Phase 3.1 Remote P1 Problem C (CLOSED)**: `HttpsDeviceClient` and `CompositeDeviceToolExecutor` reject non-2xx HTTP payloads carrying `"result"`, remove `"FAILED"` / `"OUTCOME_UNKNOWN"` from success statuses, reject `executionSucceeded == false` / `outcomeUncertain == true` / `ALLOWED && output == null`, and mark write timeouts/uncertainties conservatively without auto-retry.
  - **`LocalModelManager` Residual Hardening**: Preserves verified legacy `.backup` on restore failure and reconciles in-memory status strictly against persisted metadata + disk on metadata commit failure.
- **5-Tab Mobile Productization**:
  - Consolidated bottom navigation into **Chat (`聊天`) / Apps (`应用`) / Tasks (`任务`) / Memory (`记忆`) / Settings (`设置`)** with Light/Dark/System Material 3 theming (`PaosTheme`), bilingual `zh-CN`/`en` UI, real AAP-sourced Chat Home Dashboard (zero direct DB reads, zero unapproved cloud calls), extensible APP Center + APP Detail view, 3-section Task Center (`Running` / `Scheduled` / `History`), 1st-level Memory Center with `Local Only` vs. `Cloud Authorized` scope badges, Settings -> **Unified Permission Center** (real revocation across all 6 independent domains without merging), Settings -> Device Management, and upgrade-safe skippable 5-step Onboarding.
  - Fixed `"我今天下午有什么安排吗？"` router classification to route as Calendar read (`LOCAL_LLM`) while keeping write/reschedule/delete/cancel strictly blocked in `LOCAL` mode.
  - Added [`scripts/install.sh`](../scripts/install.sh) and [`docs/USER_GUIDE.md`](USER_GUIDE.md).
- **Gate Status**: **`CONDITIONAL PASS`** — **247 distinct / 249 total automated test executions PASS** (`169` JVM + `78` distinct / `80` executed Android Emulator E2E + static `aapt2` audits + 9 real Phase 3.8 emulator screenshots + Logcat zero-leak audit). All three carried-forward Phase 3.1 remote P1 security gates are **CLOSED**. Physical Android phone verification (Criterion O), live third-party Cloud API credentials, and Android <= 12 locale persistence remain **`BLOCKED`** pending external hardware/credentials (see [`docs/PHASE3_8_REPORT.md`](PHASE3_8_REPORT.md)).

---

## Phase 3.8.1 (`v0.4.8.1`) — Mobile MVP Final Delivery & Security Acceptance — CONDITIONAL PASS (All Security & Automated Emulator/Upgrade Gates 100% PASS; Physical Phone Pending User Hardware)

Goal: Close the final P1 security audit findings from Phase 3.8 (end-to-end APP `instanceGeneration` race, credential persistence failure `PERSISTENCE_UNCERTAIN` state machine, multi-turn historical memory privacy closure), prove real cross-version upgrade (`v0.4.7.2 -> v0.4.8.1`), tighten the real on-device 3-APP benchmark to strict `6/6`, and deliver the physical Android phone self-acceptance package.

- **P1-01 End-to-End APP Instance Generation Binding (`expectedAppInstanceGeneration`)**: Propagated `expectedAppInstanceGeneration` through `SecureToolExecutor -> AgentToolCallRequest -> GatewayAgentToolExecutor -> PhoneGateway -> AAP tools/call metadata -> Binder IPC -> AgentAapService / AapDispatcher -> Target APP`. Target APPs validate live `instanceGeneration` pre-execution and return `-32010 APP_INSTANCE_CHANGED` on mismatch; removed cached fallback in `GatewayAgentToolExecutor.queryAppInstanceGeneration()`; fail-closed `AgentAapService` persistence; legacy APPs without `instanceGeneration` are conservatively rejected on remote write replay (`MANUAL_VERIFICATION_REQUIRED`). Verified with 7 precision race/legacy JVM tests plus full real `PhoneNetworkServer` (mTLS) + `HttpsDeviceClient` + real `adb shell pm clear com.paos.notes` Android E2E (`0` rows written after clear).
- **P1-02 Global Credential Persistence Failure State Machine (`CredentialStoreState`)**: Added explicit `READY` / `MUTATING` / `UNAVAILABLE` / `PERSISTENCE_UNCERTAIN` state tracking in `KeystoreSecretStore`, `ModelConfigStore`, and `ModelRoutingPolicy`. When `SharedPreferences.commit()` returns `false`, `cachedRevision` still advances monotonically, state enters `PERSISTENCE_UNCERTAIN`, both registered `CloudRequestPermit`s AND pre-existing unregistered tasks are globally invalidated, unverified reads remain blocked across restarts, and Settings surfaces a localized danger banner (`strict LOCAL` and local rules stay unaffected). Verified with all 10 real HTTP Trap Server JVM tests (`0` leaked requests).
- **Historical Memory Privacy Closure**: Added revision-checked `grantForegroundCloudAccess(..., expectedRevision)`, `AgentRuntime.priorMemoryTokenValidator`, and multi-turn transitive memory provenance in `AgentSessionController`, preventing prior assistant replies derived from revoked, updated, or deleted memories from being forwarded to cloud models while preserving user prompts and business APP data (verified in JVM and Android encrypted Room E2E against real HTTP Trap Servers: `0` leaks).
- **Real Cross-Version In-Place Upgrade (`v0.4.7.2 -> v0.4.8.1`)**: Reproducible [`scripts/verify-upgrade-v0472.sh`](../scripts/verify-upgrade-v0472.sh) builds commit `3256103` (`v0.4.7.2`, `versionCode=14`) via `git worktree`, seeds all 4 APPs + legacy `v1` remote grant, upgrades in-place via `./scripts/install.sh` (`adb install -r`) to `v0.4.8.1` (`versionCode=16`, Notes `0.1.3/4`, Todo `0.1.2/3`, Calendar `0.1.2/3`), and verifies all 10 persistence, security, locale, and skip-onboarding assertions.
- **Strict `6/6` On-Device Benchmark & Stability**: Fixed native LiteRT-LM `Session.close()` vs `onDone()/onError()` teardown race (`callbackExitedLatch`), fixed `AgentSessionController` async-cancel `isStreaming` cleanup, enabled deterministic greedy decoding on tool-calling turns, and added schema-agnostic `LiteRtLocalModelProvider` tool-result digest unwrapping `"data"` — achieving **strict `6/6` fixed tool calling + `6/6` final-answer exact seeded marker accuracy** and **`3/3` open-ended tool calling (`2/3` exact marker accuracy)** on real `Qwen2.5-1.5B-Instruct` with `cloudHits=0` and `0` crashes.
- **Physical Phone Delivery Package**: Added [`docs/DEVICE_ACCEPTANCE_GUIDE.md`](DEVICE_ACCEPTANCE_GUIDE.md), polished [`scripts/install.sh`](../scripts/install.sh), and updated `protocol/SPEC.md`, `docs/SECURITY_AND_PRIVACY.md`, `docs/APP_DEVELOPMENT_GUIDE.md`, and `docs/USER_GUIDE.md`.
- **Gate Status**: **`CONDITIONAL PASS`** — **255 distinct / 257 total automated test executions PASS (100%)** (`174` JVM + `81` distinct / `83` executed Android Emulator E2E including real `v0.4.7.2 -> v0.4.8.1` upgrade + Logcat zero-leak audit). Physical Android phone acceptance (Criterion O / real device Wi-Fi LAN / real mobile GPU & thermals), live third-party Cloud API credentials, and Android <= 12 locale persistence remain **`BLOCKED`** pending physical phone hardware & live external credentials (see [`docs/PHASE3_8_1_REPORT.md`](PHASE3_8_1_REPORT.md)).

---

## Phase 3.8.2 (`v0.4.8.2`) — Execution Authority & Privacy Migration Closure — COMPLETED (Pending Review)

Goal: Close execution-authority lifecycle, Full Autonomous grant provenance/reclamation, active user revocation precedence, authority persistence safety, legacy model-mode migration, Simple Mode safety visibility, and BuildConfig version parity gaps without altering AAP protocols, remote device approval, or `ProactiveTaskEngine` isolation.

- **P1 Grant Provenance & Reclamation (`AutonomousGrantLedger`)**: Introduced durable write-ahead provenance tracking (`USER_GRANTED` / `AUTONOMOUS_GRANTED` / `LEGACY_UNVERIFIED`), strict first-party whitelist (`paos.notes`, `paos.todo`, `paos.calendar`) excluding third-party and remote APPs, durable user revocation overrides across local APP perms / cloud egress / revoke-all / memory cloud grants, crash-safe `pendingCleanup` reclamation preserving `USER_GRANTED` grants, and one-time fail-closed `LEGACY_UNVERIFIED` upgrade migration.
- **P1 Run-Scoped Full Autonomous Cloud & Memory Egress**: Replaced permanent `ALLOW_ALWAYS` / `ALLOW_PERSISTENT` auto-grants with run-scoped `ALLOW_ONCE` for non-sensitive data and eligible non-revoked memories; enforced mandatory explicit single-use confirmation for `SENSITIVE_ONE_TIME_ONLY` and preserved all `MemorySecretGuard` / revision / provenance checks.
- **P1 Fail-Closed Authority Persistence & Process-Restart Reset**: Checked `SharedPreferences.commit()` in `ThemeSettingsStore.setAuthorityLevel(...)`, converged runtime immediately on downgrade, prevented fail-open on commit errors, and required explicit in-process reconfirmation after restarts instead of auto-restoring `FULL_AUTONOMOUS`.
- **P1 Reliable Fail-Closed JSON Model Mode Migration**: Replaced string replacement in `LocalModelSettingsStore` with structured JSON AST migration (`CLOUD -> CLOUD`, `LOCAL -> LOCAL`, `LOCAL_FIRST -> LOCAL`, `AUTO -> LOCAL` with one-time opt-in notice, unknown/corrupted/commit-failed -> fail-closed `LOCAL`) while preserving all other runtime parameters.
- **P2 Simple Mode Safety Banner & Unified BuildConfig Versioning**: Kept Full Autonomous warning banner and simplified Auto-Write indicator visible in Simple Mode; bumped official versions (`Phone Agent 0.4.8.2 / 17`, `Notes 0.1.4 / 5`, `Todo 0.1.3 / 4`, `Calendar 0.1.3 / 4`) and bound AAP `APP_VERSION` directly to Gradle `BuildConfig.VERSION_NAME`.

---

## Phase 3.8.3 (`v0.4.8.3`, code 18) — Permission Revocation Reliability & Legacy Authorization Migration

- Serialize user actions and mode transitions, verify underlying revocation, and block access when persistence is uncertain.
- Recheck cached tools, cloud scopes, foreground memory and historical provenance at use and HTTP dispatch. Keep task-bound memory separate.
- Recover interrupted or corrupt ledgers by scanning all grant stores. Never infer user intent from an old execution level.
- Review [acceptance results, failure injection and remaining limits](PHASE3_8_3_REPORT.md) before advancing. Business APK versions and AAP v0.1 are unchanged.

---

## Phase 3.9 (`v0.4.9`, code 19) — Autonomous Planning & Intelligent Execution Agent — CONDITIONAL PASS

Goal: Upgrade PAOS from multi-turn tool calling to a goal-directed autonomous planning, dynamic replanning, evidence-verified execution, encrypted checkpoint recovery, and reproducible benchmark system without creating a second tool execution chain or weakening Phase 3.8.3 security invariants.

- **Pure-JVM Autonomous Core (`android/agent-core/.../autonomous/`)**:
  - `CapabilityCatalog` (dynamic live tool/APP discovery, untrusted metadata wrapping, zero hardcoded Notes/Todo/Calendar workflows).
  - `TaskRouter` (zero-extra-LLM Fast/Slow path selection, decoupled from Cloud/Local mode, mid-run `FAST_ESCALATED_TO_SLOW` preserving committed writes).
  - `PlanningEngine` & `PlanValidator` (structured JSON DAG planning, Kahn cycle check, live tool verification, max step budget, no privilege fields, bounded repair & explicit degradation).
  - `AutonomousTaskOrchestrator` (serial DAG execution via unified `AgentRuntime` + `SecureToolExecutor`, conflict-aware dynamic replanning preserving committed writes, `OUTCOME_UNKNOWN` pause, `ExecutionBudgetTracker` with loop/no-progress guards, explicit safe checkpoint recovery checking live permissions & APP `instanceGeneration`).
  - `GoalVerifier` (evidence-first verification across 7 statuses preventing false success without matching tool evidence and distinguishing write-committed-but-unverified).
- **Android Integration, Encrypted Checkpoints & UI (`android/phone-agent/`)**:
  - `SessionDatabase` v3 -> v4 (`MIGRATION_3_4`) adding `AES-256-GCM` encrypted `autonomous_task_checkpoints` table with revocation redaction and zero auto-resume on restart.
  - Event-driven bilingual `AutonomousPlanCard` & `RecoverableCheckpointCard` embedded cleanly in `ChatHomeTab` (Simple Mode default collapse preserving safety/verification notices; Light/Dark support; zero hidden reasoning).
- **Gate Status**: **`CONDITIONAL PASS`** — **231 / 231 JVM unit & 15-scenario Deterministic Mock Benchmark + HTTP-Trap tests PASS** + **85 unique / 94 executed Android Emulator E2E methods PASS** across 3 verified logs on final `v0.4.9` APK (including Phase 3.7–3.8 real `Qwen2.5-1.5B-Instruct`, OS offline, `pm clear`, in-place upgrade, mTLS replay rejection, Phase 3.9 3-APP conflict replan + Room v3->v4 encrypted recovery + 4 bilingual screenshots + Logcat zero-leak audit). Real external Cloud LLM Benchmark (`Real LLM Suite`), physical Android phone hardware (Criterion O), and Android <= 12 persistence remain **`BLOCKED`** pending live cloud API credentials / physical phone hardware (see [`docs/AUTONOMOUS_AGENT.md`](AUTONOMOUS_AGENT.md) and [`docs/PHASE3_9_REPORT.md`](PHASE3_9_REPORT.md)).

---

## Phase 3.9.1 (`v0.4.9.1`, code 20) — Autonomous Agent Reliability & Security Closure — CONDITIONAL PASS

Goal: Close all P1/P2 autonomous execution reliability, crash-recovery, privacy-provenance, goal-verification, and benchmark gaps identified in Phase 3.9 static review without expanding scope into Phase 4.

- **P1-01 & P1-05 Operation-Level Ledger & Logical Idempotency Keys (`AutonomousOperationLedger.kt`, Room `v5` `MIGRATION_4_5`)**:
  - Persists every autonomous write operation (`PREPARED -> DISPATCHED -> CONFIRMED_SUCCESS / DEFINITELY_FAILED / OUTCOME_UNKNOWN`) in AES-256-GCM encrypted `autonomous_operation_records` before IPC dispatch; refuses dispatch if ledger persistence fails (`OPERATION_LEDGER_WRITE_FAILED`).
  - Persists `CONFIRMED_SUCCESS` **before** clearing `PendingWriteJournal`, preserving the journal as `OUTCOME_UNKNOWN` if ledger confirmation fails and blocking duplicate writes (`DUPLICATE_WRITE_PREVENTED`) across hard process kill (`am force-stop`), crash recovery, and dynamic replanning `stepId` changes.
  - Generates deterministic AAP-safe (`<= 64` chars, length-prefixed SHA-256 `pt2-<40hex>`) logical-task-level idempotency keys using monotonic `operationSequence` (`taskId`, `logicalOperationId`, `targetGrantScopeKey`, `aapToolName`, `canonicalArgsHash`) so independent identical-args writes across steps never collide.
- **P1-02 & P1-04 Fail-Closed Checkpoint Recovery & Persistence (`CheckpointRecoveryValidator.kt`, `SessionDatabase` `v5`)**:
  - Upgrades checkpoints to schema `v2` (`credentialRevision`, `usedOneTimeMemory`, `stepArtifacts`, `originalRequirements`, `nextOperationSequence`) with `deleted_checkpoints` tombstones preventing late callback resurrection; `saveCheckpoint(...) -> Boolean` never emits `TaskCheckpointSaved` or publishes UI state on disk failure.
  - Reloads latest checkpoint by `taskId` from Room on resume and strictly rejects legacy `v1` checkpoints (`LEGACY_CHECKPOINT_UNSUPPORTED`), unresolved writes, cross-provider `providerFingerprint` drift, rotated `credentialRevision`, expired one-time cloud egress / memory consent, revoked egress/memory provenance, and missing, `null`, or mismatched APP `instanceGeneration` keyed by full `targetGrantScopeKey` (0 HTTP calls to mismatched providers verified via real HTTP Trap Servers).
- **P1-03 Business-Evidence `GoalVerifier` (`GoalVerifier.kt`, `PlanValidator.kt`)**:
  - Extracts structured `GoalRequirement`s (`minRequiredWrites`, expected side effects, target object IDs) and enforces strict evidence verification across both Fast Path and Slow Path: rejects read-only masquerades, empty `suggestedTools` on write goals, write-count shortages, target object-ID mismatches, partial step failures, and semantic verifier timeouts/errors/malformed JSON (`UNVERIFIED`, never false `COMPLETED`).
- **P2-01, P2-02, P2-03 Mid-Run Escalation, Structured `StepArtifact` & Active-Only Budget**:
  - Real safe post-tool-batch `Fast -> Slow` escalation inside `AgentRuntime` (`TaskEscalatedToSlowPath`) preserving prior writes without duplication.
  - Structured `StepArtifact` reconstruction across recovery wrapped in `UNTRUSTED_STEP_ARTIFACT_DATA_NOT_INSTRUCTIONS` with live cloud-egress and one-time filtering.
  - Active-only budget tracking (excludes human approval/egress wait, avoids double-billing degraded direct turns, explicit `BudgetExtension` on user-approved resume).
- **Reproducible Real Cloud LLM Benchmark Entry**: Added `RealCloudLlmBenchmarkTest` (7 live scenarios) and `./scripts/run-real-llm-benchmark.sh` (exits cleanly with code `2` / `BLOCKED` when `PAOS_BENCH_*` env vars are absent; zero fabrication).
- **Gate Status**: **`CONDITIONAL PASS`** — **246 / 246 executed JVM tests PASS** (`0` failures, `0` errors across 16 modules with `--rerun-tasks`, plus `7` cleanly skipped live-benchmark tests; includes `R01`–`R20` reliability/security/HTTP-trap tests) + **90 unique Android E2E test methods (`184` executions) PASS in one unbroken `./scripts/e2e-verify.sh` run** (including real two-process `am force-stop` zero-duplicate recovery and Logcat zero-leak scan) + **real cross-version in-place upgrade `./scripts/verify-upgrade-v049.sh` (`v0.4.9 / code 19 -> v0.4.9.1 / code 20`) PASSED** (`91` unique Android E2E methods total). Live external Cloud LLM Benchmark (`PAOS_BENCH_*` absent) and physical Android phone hardware (Criterion O) remain **`BLOCKED`** (see [`docs/PHASE3_9_1_REPORT.md`](PHASE3_9_1_REPORT.md)).

---

## Phase 3.9.2 (`v0.4.9.2`, code 21) — Final Autonomous Agent Reliability Closure — CONDITIONAL PASS

Goal: Close the final four P1 reliability/privacy/verification gaps identified in Phase 3.9.1 static audit and tighten the `RealCloudLlmBenchmarkTest` harness without expanding scope into Phase 4.

- **P1-01 Fail-Closed Operation Ledger Reads (`AutonomousOperationLedger.kt`, `SessionRepository.kt`, `CheckpointRecoveryValidator.kt`, `SecureToolExecutor.kt`, `AutonomousTaskOrchestrator.kt`)**:
  - Replaced silent `emptyList()`/`null`/`mapNotNull` fallbacks with `LedgerReadResult<T>` distinguishing empty vs. `STORAGE_READ_ERROR` vs. `DECRYPTION_OR_CORRUPTION` (verifying AES-256-GCM decryption, JSON parse, and SQLite row-vs-payload integrity).
  - Any ledger read failure fails closed with `OPERATION_LEDGER_UNAVAILABLE`, blocks write dispatch and checkpoint recovery, never auto-clears the ledger, and preserves `PendingWriteJournal`. Terminal `CONFIRMED_SUCCESS` records cannot be downgraded or overwritten by ordinary failure/cancellation paths.
- **P1-02 Unified Privacy-Safe Execution Evidence Projection (`StepArtifactManager.kt`, `AgentRuntime.kt`, `SecureToolExecutor.kt`, `PlanningEngine.kt`, `GoalVerifier.kt`, `AutonomousTaskOrchestrator.kt`)**:
  - Strictly separated full local trusted evidence from cloud-facing evidence projections routed centrally through `StepArtifactManager` across planning, step execution, replanning, semantic verification, and recovery.
  - `businessObjectId`, `businessRevision`, private content, conflict/error details, and derived summaries never enter cloud HTTP request bodies when egress is denied, unapproved (including write-commit-before-egress crash window where commits default to `cloudEgressApproved = (dataClassification == PUBLIC)`), revoked, or expired one-time (`allowOneTimeArtifacts = false` on recovery). Verified `0` marker leaks across raw loopback HTTP request bodies (`Phase392PrivacyHttpTrapTest`).
- **P1-03 Legitimate Identical-Args Independent Writes vs. Illegal Retries (`SecureToolExecutor.kt`, `ApprovalAndPrivacy.kt`, `UiInteractionCoordinator.kt`)**:
  - Preserves hard blocking (`DUPLICATE_WRITE_PREVENTED`) for same `logicalOperationId` retries, `planRevision` replan duplicates, recovery repeats, and `DISPATCHED`/`OUTCOME_UNKNOWN` unresolved writes, while allowing legitimate identical-args writes (same step, distinct planned steps within explicit user multi-count, or explicit non-auto-approvable `isAdditionalDuplicateWarning` confirmation). Verified against real `PAOS Notes` Room DB (`2` identical notes created cleanly; `1` note on replan/recovery).
- **P1-04 Accurate `GoalVerifier` & `PlanValidator` (`GoalVerifier.kt`, `PlanValidator.kt`)**:
  - Enforces strict `READ`/`CREATE`/`UPDATE`/`DELETE` & `WRITE`/`DESTRUCTIVE` separation, targeted APP/tool matching, canonical deduplication by `logicalOperationId`/`idempotencyKey` with 1:1 exclusive evidence assignment across independent requirements, Fast Path external-action verification even without write permissions (`REQUIRED_PERMISSION_OR_TOOL_UNAVAILABLE`), read-only schedule query exemption (`查询我今天的日程安排` / `我今天下午有什么安排吗？` / `check my schedule`), and `PlanValidator` rejection of replans that drop unmet immutable requirements (`PLAN_DROPPED_REQUIRED_ACTION`).
- **Tightened `RealCloudLlmBenchmarkTest` + `BenchmarkEvaluator`**:
  - Tightened all 7 live cloud benchmark assertions (true tri-APP Notes+Todo+Calendar, Calendar conflict replan, strict permission denial, real mid-task interrupt + checkpoint resume zero-duplicate, independent ground-truth `BenchmarkEvaluator`) plus structured JSON & Markdown report output and always-running `T12` evaluator verification (`./scripts/run-real-llm-benchmark.sh` exits honestly with code `2` / `BLOCKED` when `PAOS_BENCH_*` absent).
- **Gate Status**: **`CONDITIONAL PASS`** — **252 / 252 executed JVM tests PASS** (`0` failures, `0` errors across 16 modules with `--rerun-tasks`, `214/214` Gradle tasks executed, plus `7` cleanly skipped live-benchmark tests; includes `T01`–`T12` and `LocalizationResourcesIntegrityTest`) + **91 unique Android E2E test methods (`93` executions) PASS in one single unbroken `./scripts/e2e-verify.sh` run** (`e2e-verify-20261213-180441.log`, `15m47s`, including real Room SQLite ledger corruption fail-closed + real `PAOS Notes` identical-args writes, real two-process `am force-stop` recovery, real `Qwen2.5-1.5B-Instruct` `6/6` fixed + `3/3` open-ended tool calling with `cloudHits=0`, static `aapt2` audits, and Logcat zero-leak scan) + **real cross-version in-place upgrade `./scripts/verify-upgrade-v0491.sh` (`v0.4.9.1 / code 20 -> v0.4.9.2 / code 21`) PASSED**. Live external Cloud LLM Benchmark (`PAOS_BENCH_*` absent), physical Android phone hardware (Criterion O), and Android <= 12 locale persistence remain **`BLOCKED`** (see [`docs/PHASE3_9_2_REPORT.md`](PHASE3_9_2_REPORT.md)).

---

## Phase 3.10 (`v0.5.0`, code 22) — Agent Intelligence Evaluation & Enhancement — CONDITIONAL PASS (Automated Hardening, Evaluator & Real-DB E2E 100% PASS; Live Cloud 20-Scenario Benchmark `BLOCKED` Pending Credentials)

Goal: Shift R&D focus from autonomous-agent infrastructure scaffolding to measurable real-world agent intelligence, closing Phase 3.9.2 excess-duplicate & live one-time egress residuals, strengthening intent/planning/multi-turn context/content-aware verification, and building a 20-scenario bilingual real-cloud evaluation suite without introducing heavyweight multi-agent frameworks or entering Phase 4.

- **Phase 3.9.2 Residual Closure (`SecureToolExecutor.kt`, `AutonomousOperationLedger.kt`, `StepArtifactManager.kt`)**:
  - Removed the same-step identical-write quota bypass (`allFromCurrentFreshStepAttempt`) and replaced global integer quotas with per-`(appId, actionKind)` `operationQuotas`; excess identical writes (same-step or cross-step, even with newly minted `logicalOperationId`s) now pause for mandatory non-auto-approvable `isAdditionalDuplicateWarning` confirmation or hard-block with `DUPLICATE_WRITE_PREVENTED`. Verified against real `PAOS Notes` Room DB (`actualCount == 1` under `AUTO_APPROVE_WRITES`).
  - Added live send-time one-time cloud egress re-verification (`isOneTimeEgressStillValid`) across `StepArtifactManager` and `AgentSessionController`, preventing stale boolean flags from leaking revoked cross-step or multi-turn artifacts.
- **Model-Driven Intent, Compact Planning & Multi-Turn Context (`PlanningEngine.kt`, `PlanValidator.kt`, `CapabilityCatalog.kt`, `AgentSessionController.kt`, `AgentSystemPrompt.kt` `v1.3.0`)**:
  - Extended existing `PlanningEngine` JSON output with optional compact `PlanIntentSummary` (zero extra intent LLM service, Fast Path overhead unchanged); enforced `PLAN_UNSOLICITED_WRITE_FOR_ADVICE` rejection, forbidden privilege keys inside `intent`, and clean `WAITING_USER / CLARIFICATION_REQUIRED` pausing for ambiguous goals.
  - Added privacy-safe session-scoped `BusinessObjectReference` (`UNTRUSTED_RECENT_BUSINESS_OBJECTS_REFERENCE_ONLY`, cleared on New Chat / provider change / egress revocation) enabling verified multi-turn object follow-ups (`"把刚才创建的那个待办标记为已完成"` verified in real `PAOS Todo` Room DB), plus generic schema `argHints` in `CapabilityCatalog`, low-cost in-step parameter self-correction guidance, and inline-text local tool suppression in `LocalStructuredToolCallParser`.
- **Content-Aware `GoalVerifier` & Execution Efficiency Telemetry (`GoalVerifier.kt`, `ExecutionBudget.kt`, `AutonomousTaskOrchestrator.kt`)**:
  - Upgraded `GoalVerifier` with local-only `@Transient localVerifiedFields` verification across `expectedTitle`, `expectedContentKeywords`, `expectedStatus`, `expectedDateOrTime`, `expectedDurationMinutes`, and `expectedMaxCount` (`BUSINESS_CONTENT_MISMATCH`, `EXCESS_WRITE_COUNT`), anaphoric past-reference stripping (`刚才创建的`), and strict reply-vs-status honesty across Fast & Slow paths (preserving valid model prose and never turning `writeCommittedButUnverified` into `RunState.FAILED`).
  - Added `planningDurationMs`, `promptTokensUsed`, `completionTokensUsed`, and `userConfirmationsCount` to `BudgetUsageSnapshot`.
- **20-Scenario Agent Intelligence Benchmark & Unified Reporter (`RealCloudLlmBenchmarkTest.kt`)**:
  - Expanded live Cloud LLM benchmark to **20 scenarios (`S01`–`S20`, Categories A–E)** with controlled persisted post-checkpoint interrupt in `S19`, 8-category `FailureCategory` taxonomy, independent ground-truth `BenchmarkEvaluator`, and JSON/Markdown `BenchmarkSuiteReport` separating `REAL_CLOUD_LLM` from `DETERMINISTIC_MOCK_SUITE`.
- **Gate Status**: **`CONDITIONAL PASS`** — **261 / 261 executed JVM tests PASS** (`0` failures, `0` errors across 16 modules with `--rerun-tasks`, `214/214` Gradle tasks executed, plus `20` honestly skipped live-cloud benchmark scenarios) + **92 unique Android E2E test methods (`94` executions) PASS in one unbroken `./scripts/e2e-verify.sh` run** (`e2e-verify-20261213-193756.log`, `15m19s`, including real `PAOS Notes` excess duplicate block, real `PAOS Todo` multi-turn resolution, real `Qwen2.5-1.5B-Instruct` offline & tool suites, static `aapt2` audits, and Logcat zero-leak scan) + **real cross-version in-place upgrade `./scripts/verify-upgrade-v0492.sh` (`v0.4.9.2 / code 21 -> v0.5.0 / code 22`) PASSED**. Live 20-scenario Cloud LLM Benchmark (`PAOS_BENCH_*` absent, `./scripts/run-real-llm-benchmark.sh` exit `2`, actual live-model intelligence gain `PENDING / UNVERIFIED`), physical Android phone hardware (Criterion O), and Android <= 12 locale persistence remain **`BLOCKED`** (see [`docs/PHASE3_10_REPORT.md`](PHASE3_10_REPORT.md)).

---

## PAOS AI Camera 0.1 (`com.paos.camera`, `v0.1.0`, code 1) — Camera2 Foundation & Hardware Capability Probe — EMULATOR & STATIC PASS / XIAOMI 15 PRO REAL-DEVICE `PENDING`

Goal: Establish a standalone offline Android Camera2 application (`android/apps/camera/`) with hardware capability probing, live viewfinder, standard JPEG gallery capture, and JSON diagnostics export — laying a verified hardware foundation before Phase 0.2 manual controls or future multimodal AI integration.

- **Standalone Offline Module (`android/apps/camera`, `com.paos.camera`, `v0.1.0`, `versionCode = 1`)**:
  - Uses Jetpack Compose Material 3 + `:android:app-locale` (`Follow System / 简体中文 / English`) and PAOS dev signing under `PAOS_ENV_ROOT`; **zero `INTERNET`, `RECORD_AUDIO`, `READ_MEDIA_*`, `LOCATION`, `QUERY_ALL_PACKAGES`, or Accessibility permissions** (only `CAMERA` + API <= 28 `WRITE_EXTERNAL_STORAGE`), `allowBackup = false`, zero AI / AAP dependencies.
  - **`CameraCapabilityScanner` & `CameraCapabilityEvaluator`**: Scans all accessible `CameraManager.cameraIdList` without hardcoded Camera IDs, isolates per-lens query errors, separates logical multi-cameras from nested `physicalCameraIds`, strictly evaluates `MANUAL_SENSOR` (shutter/ISO), focus (`minimumFocusDistance > 0`), and `MANUAL_POST_PROCESSING` (white balance color-correction keys), collects non-PII `DeviceBuildInfo`, and exports pure JSON via clipboard or `FileProvider` Share Intent.
  - **`Camera2Controller` & `RealCamera2Backend`**: Dedicated `HandlerThread`, generation-guarded `CameraDevice`/`CameraCaptureSession`/`ImageReader` lifecycle, aspect-ratio-correct Compose `TextureView`, automatic 3A (`CONTROL_MODE_AUTO`, never `AE_OFF`), real `CaptureResult` telemetry observation, standard JPEG still capture with `JPEG_ORIENTATION`, and `MediaStore` `Pictures/PAOS AI Camera` saving with `IS_PENDING` and automatic cleanup on failure.
- **Verification Status**:
  - **Static & Build**: PASS (`camera-debug.apk` built cleanly; `aapt2 dump permissions` audit verified).
  - **JVM Tests**: `11/11` AI Camera JVM tests PASS; `288/288` total executed PAOS JVM tests across 17 modules PASS (`0` regressions).
  - **Dedicated PAOS Emulator Instrumented Tests (Fake Camera Provider + Real MediaStore)**: `6/6` PASS (`8.165s`, Xiaomi 15 Pro untouched).
  - **Xiaomi 15 Pro (HyperOS 4.0.5.0) Real-Device Capability Probe**: **VERIFIED** (`2410DPN6CC / OS4.0.5.0.XOBCNXM`, Logical Rear `0` [`phys 2/3/4`] + Fixed-Focus Front `1`; see [`docs/AI_CAMERA_DEVICE_VALIDATION.md`](AI_CAMERA_DEVICE_VALIDATION.md)).

---

## PAOS AI Camera 0.2 (`v0.2.0`, code 2) & 0.2.1 (`v0.2.1`, code 3) — Camera Parameter Control Closure & Xiaomi 15 Pro Hardware Acceptance — HARDWARE CONTROLS & AUTOMATED SUITES PASS

Goal: Build and harden a unified, closed-loop Camera2 parameter control & Pro Mode architecture (Shutter, ISO, Focus, White Balance, Logical Multi-Camera Zoom/Lens switching, reserved `AiPhotographyPolicy` with strict user-lock precedence) and verify actual hardware effectiveness on **Xiaomi 15 Pro (`OS4.0.5.0.XOBCNXM`)** without adding AI models or network permissions.

- **Phase 0.2 (`v0.2.0`, code 2)**: Unified `CameraControlState` / `CameraControlEngine` / `StillCaptureCorrelator`, async non-blocking `RealCamera2Backend`, bilingual Pro Mode HUD/panel, and reserved `AiPhotographyPolicy`.
- **Phase 0.2.1 (`v0.2.1`, code 3) Closure**:
  - **Real-Time Exposure Priority**: Probes standard API 36+ `CONTROL_AE_PRIORITY_MODE` without breaking `compileSdk=35`; falls back cleanly on Xiaomi 15 Pro (`[OFF]`) to lightweight `LocalExposureFeedbackSolver` driven by a low-res `176×144` `YUV_420_888` metering reader attached ONLY when local Shutter-Priority / ISO-Priority is active (zero overhead in AUTO/Manual, deadband/damping/settle-gated, never alters locked parameter).
  - **White Balance Lock & Real Hardware 3×3 CCM**: Strictly separates `AUTO_AWB` lock (`awbLock=true`) from `MANUAL_CC` lock (`AWB_OFF` + user RGBG gains + real `CaptureResult.COLOR_CORRECTION_TRANSFORM` 3×3 matrix instead of flat identity).
  - **Unified Coordinate Mapping (`CameraCoordinateMapper`)**: Exact `TextureView` center-crop inversion, portrait/landscape rotation, front mirroring, zero double zoom-crop under `CONTROL_ZOOM_RATIO`, legacy `SCALER_CROP_REGION` parity, and future Cloud AI subject bounding-box mapping (`focusSubjectBox`).
  - **Logical Multi-Camera 35mm-Equivalent Lens Discovery**: Uses `SENSOR_INFO_PHYSICAL_SIZE` to accurately discover `0.6x / 1x / 5x` on Xiaomi 15 Pro with zero hardcoded IDs.
  - **Request Versioning, Capture Snapshot Isolation & Concurrency**: Monotonic `requestVersion` prevents stale `CaptureResult` verification; immutable `CaptureExecutionSnapshot` & `sessionGeneration` checks isolate still captures; `onRequestUpdateFailed` marks failed requests `FAILED / UNVERIFIED`; `openLock` + `scanInFlight` + monotonic `latestGeneration` eliminates cold-start double-open races; single-pass `scanDeviceWithRaw()` & coalesced repeating requests optimize preview/shutter responsiveness.
- **Verification Status**: `camera-debug.apk` (`v0.2.1 / code 3`) built (`aapt2` zero forbidden permissions); **`31/31`** AI Camera JVM tests & **`308/308`** full 17-module PAOS JVM tests PASS; **`12/12`** dedicated emulator instrumented tests PASS (`8.652s`); **Xiaomi 15 Pro (`<REDACTED_SERIAL>`) real-device `RealDeviceCamera2HardwareVerificationTest` PASS** (`50s`, `OK (1 test)`, cold start `506ms` zero crashes — see [`docs/AI_CAMERA_0_2_1_REPORT.md`](AI_CAMERA_0_2_1_REPORT.md) and [`docs/AI_CAMERA_DEVICE_VALIDATION.md`](AI_CAMERA_DEVICE_VALIDATION.md)). Ready for Phase 0.3 upon user visual confirmation.

---

## PAOS AI Camera 0.3 (`v0.3.0`, code 4) — Cloud Multimodal AI Photography — CONDITIONAL PASS (Automated JVM, Loopback HTTP & Full Emulator E2E 100% PASS; Live Cloud & Xiaomi 15 Pro 5-Scene Validation `PENDING`)

Goal: Add user-triggered cloud multimodal AI scene understanding and structured photography strategy execution directly inside the standalone `com.paos.camera` app while closing Phase 0.2.1 audit residuals, keeping normal viewfinder/shutter unblocked, and strictly preserving user-locked and mid-flight-edited controls.

- **Phase 0.2.1 Pre-Fixes**: Unified `controlMutationLock` + `UserParameterEpochs` serializing user edits, `LocalExposureFeedbackSolver`, physical-lens re-clamps, and AI policies; 8-slot `LumaSample` ring buffer correlated to `CaptureResult.SENSOR_TIMESTAMP` (`lumaTimestampNs`); strict convergence assertions in `RealDeviceCamera2HardwareVerificationTest`; full `e2e-verify.sh` sync; redacted real device serials across docs.
- **Cloud Multimodal Provider & Keystore**: Minimal permission addition (`INTERNET` only, `usesCleartextTraffic="false"` + loopback-only test `network_security_config.xml`); standalone `OpenAiMultimodalPhotographyProvider` (HTTPS-only, HTTP/1.1 keep-alive, `instanceFollowRedirects=false`, immediate `CancelSignal`, zero auto-retry, error secret sanitization); standalone `AndroidKeystoreCameraSecretStore` (AES-256-GCM bound to normalized Base URL) + `AiModelSettingsScreen`.
- **Active Single-Frame Full-Frame Pipeline**: Upgraded secondary `YUV_420_888` `ImageReader` to full preview aspect-ratio (`960..1440px`, avoiding `176×144` thumbnails) for single-shot `TEMPLATE_PREVIEW` upright/mirrored `<=1024px` Q82 JPEG capture strictly in memory (zero session rebuild, zero gallery writes, zero upload without explicit **AI Analyze** click) + `<0.3ms` pure-arithmetic `16×12` `SceneFingerprint`.
- **Strict Validation, User Authority & Scene Validity**: Fail-closed `AiStrategyParserValidator` rejecting malformed JSON, out-of-bounds boxes, and forbidden lens/zoom/shutter/lock-override directives; `SceneValidityEvaluator` pausing auto-apply (`STALE_AWAITING_CONFIRM` with **Re-analyze** / **Apply Anyway**) when session, lens, zoom, orientation, time (`>25s`), or scene framing drifts; auto-apply preserving user-locked & mid-flight-edited params + **Undo AI** + **Restore AUTO** + 7-stage `AiAnalysisTimings` (`P50`/`P90`) + bilingual `zh-CN`/`en` UI.
- **Verification Status**: **`CONDITIONAL PASS`** — `camera-debug.apk` (`v0.3.0 / code 4`, `18M`) built & `aapt2` audited; **`39/39`** AI Camera JVM/loopback-HTTP tests & **`316/316`** executed workspace JVM tests PASS (`20` live-cloud benchmarks skipped); full unbroken **`./scripts/e2e-verify.sh` PASS** (`e2e-verify-20261216-203607.log`, `15m1s`, **AI Camera `18/18` PASS** + all PAOS suites + Logcat zero-leak audit). Live cloud multimodal API runs and Xiaomi 15 Pro 5-scene photo comparison remain honestly **`PENDING`** pending USB phone + cloud credentials (see [`docs/AI_CAMERA_0_3_REPORT.md`](AI_CAMERA_0_3_REPORT.md) and [`docs/AI_CAMERA_DEVICE_VALIDATION.md`](AI_CAMERA_DEVICE_VALIDATION.md)).

---

## Phase 4 (Planned) — Ecosystem Tooling, MCP Adapter & Advanced Capabilities

Entry Criteria:
- Phase 3 / Phase 3.8.1 user validation of Criteria **O** (physical Android phone & Wi-Fi LAN via [`docs/DEVICE_ACCEPTANCE_GUIDE.md`](DEVICE_ACCEPTANCE_GUIDE.md)) and live external Cloud API completed.
- All Phase 3.1 remote P1 gates, Phase 3.8.1 end-to-end APP `instanceGeneration` binding (`P1-01`), global credential persistence failure state machine (`P1-02`), and multi-turn historical memory privacy closure are now **CLOSED** with real mTLS HTTPS, real HTTP Trap Servers, and real Android Binder/Room E2E verification.

- Stateless **MCP Adapter** exposing permitted tools to desktop MCP clients while preserving Gateway permissions, approval rules, and idempotency keys.
- Mac Keychain / Secure Enclave private key backing, optional QR/mDNS assisted pairing UX, and additional Desktop/Phone capability providers.
- Optional local on-device `ModelProvider` / hybrid routing and additional offline first-party APPs (Finance, Fitness).

## PAOS AI Camera 0.4 (`v0.4.0`, code 5) — Manual photography review pending

- Implemented goal-driven AI, joint shutter and ISO selection from AE telemetry, subject metering, relative AWB adjustments, per-parameter undo and hardware confirmation. Single-frame uploads remain user-triggered. AI cannot change lenses or zoom.
- Built and tested with PAOS JVM regression, the isolated Android emulator and Xiaomi 15 Pro Camera2 using a simulated strategy. A real cloud model processed synthetic charts only. The provisional 768 px default had a median of 2396 ms across three chart requests.
- **PENDING** Six matched AUTO/AI photo pairs, subjective evaluation and live camera-to-hardware cloud latency. Scope ends at 0.4.
- [Implementation and verification](AI_CAMERA_0_4_REPORT.md) · [Latency](AI_CAMERA_0_4_LATENCY.md) · [Photo evaluation](AI_CAMERA_0_4_PHOTO_EVALUATION.md)

## PAOS AI Camera 0.5 (`v0.5.0`, code 6) — Phone Agent handoff

- Added five discovered AAP tools, explicit read/write grants, transactional replay, a persistent queue and a bilingual foreground handoff. Camera keeps its own model settings and requires user actions for upload and capture.
- Verified emulator Camera2 JPEG storage, task metadata and authorized Notes round-trip with deterministic model responses. Xiaomi 15 Pro passed foreground discovery, task preparation, handoff, lookup and cancellation after warming the apps.
- **PENDING** Unassisted HyperOS cold start, live model planning, real-scene shutter and Notes workflow on the phone. See [scope and limitations](AI_CAMERA_0_5_REPORT.md).

## PAOS AI Camera 0.6 (`v0.6.0`, code 7) — Foreground Agent controls

- Added task-bound parameter patches, adaptive exposure and color goals, and user-confirmed scene analysis through the existing SDK. Camera keeps its own model settings and manual shutter.
- Verified exact handoff, permission revocation, command replay, preview verification and separate still/save outcomes. JVM regression passed with 326 executed and 20 skipped. The isolated emulator passed 28 selected tests including a saved JPEG and Notes round-trip.
- On Xiaomi 15 Pro, the live assistant completed all five text flows after the provider recovered. ISO and highlight protection were applied. The shutter request and motion goal were partially verified. Scene analysis waited for user confirmation.
- **PENDING** Unassisted HyperOS cold starts, real image upload, physical shutter, photo quality and live Notes approval. See [the 0.6 verification report](AI_CAMERA_0_6_REPORT.md).

## PAOS AI Camera 0.7 (`v0.7.0`, code 8) — Visual understanding and user-triggered continuation

- Added foreground single-frame visual questions, transcription, extraction and summaries. Camera maintains its own model configuration and requires confirmation for each upload.
- Added `camera.prepare_vision` and `camera.get_vision_result`, separate vision grants, sensitive one-time cloud egress and explicit write approval. The original assistant chat can resume a verified task on demand.
- Verified real model planning and visual recognition on four synthetic inputs in the isolated emulator with actual Notes, Calendar and Todo writes. Xiaomi 15 Pro installation, text-only planning, handoff, return and cancellation passed. Real-device image upload, real-device business writes and subjective image quality remain **PENDING**. See [acceptance scope and results](AI_CAMERA_0_7_REPORT.md).

## PAOS AI Camera 0.8 (`v0.8.0`, code 9) — Multi-step autonomous visual task execution

- Unified generic foreground handoff pausing (`RunState.WAITING_HANDOFF`, `PlanStepStatus.WAITING_HANDOFF`, `GoalVerificationStatus.WAITING_HANDOFF`) and user clarification pausing (`PlanStepStatus.WAITING_CLARIFICATION`, `PendingClarificationRef`, `UserClarificationEntry`) directly into `AgentRuntime`, `AutonomousTaskOrchestrator`, `CheckpointRecoveryValidator`, `AutonomousOperationLedger`, Chat UI, and Task Center — eliminating premature step completion and duplicate writes on repeated resume clicks.
- Added sequential multi-capture vision support (`VisionSourceRef` + Camera Room `v3 -> v4` `visionVersion` tracking), per-APP required field clarification nuance (date-only Todos do not require clock time or timezone), sticky cross-step/cross-restart `hasUntrustedExternalEvidence` write-approval enforcement (even in `FULL_AUTONOMOUS` mode), and zero raw sensitive vision prose persistence in checkpoints.
- Verified with **337 / 337 executed JVM tests PASS** (0 failures, 20 live-cloud benchmarks skipped) plus **34 Android API 35 emulator instrumented tests PASS** (`CameraTasksTest` 2/2 including Room `v3 -> v4` migration, `CameraAppInstrumentedTest` 18/18, `Phase08VisualMultiStepE2eTest` 1/1 across real Camera/Notes/Todo/Calendar Binder IPC + encrypted Room checkpoint/ledger, `CameraHandoffTest` 1/1, `CameraChatTest` 2/2, `VisionHostTest` + `VisionWorkflowTest` 2/2, `Phase39AutonomousAgentE2eTest` 2/2, and 6 standalone `Phase391CrashRecoveryAndClosureE2eTest` tests). Live cloud model joint runs and Xiaomi 15 Pro real-device interactive validation remain honestly **`PENDING`**. See [0.8 delivery and verification report](AI_CAMERA_0_8_REPORT.md).

## PAOS AI Camera 0.8.1 (`v0.8.1`, code 10) — Final Security & Reliability Closure (Development Frozen Pending Review)

- **Cross-Step Uncertainty Protection**: Promoted privacy-safe structural uncertainty metadata (`hasGeneralUncertainty`, `injectionDetected`, `hasStructuredFields`, `hasCompleteDate`, `hasIncompleteDate`, `hasCompleteDateTime`, `missingFieldCodes`, `partialMonthDay`) directly onto task-level `VisionSourceRef` persisted in encrypted checkpoints, ensuring uncertainty checks remain active across steps, dynamic replans, pauses, and app restarts even if the model does not re-read `camera.get_vision_result`, without over-restricting plain Notes or complete date-only Todos.
- **Precise Clarification Binding & Consistency (`ClarificationMatcher`)**: Bound confirmations to `(taskId, stepId, sourceId, version, confirmedFields, confirmedValues)`, supporting partial clarifications (re-asking only remaining missing fields with zero writes/LLM calls), cleanly separating `CLARIFICATION_ANSWER` / `CANCEL_TASK` / `NEW_TASK` / `GENERAL_CHAT` so unrelated messages never unlock restrictions, and programmatically enforcing final business write parameter consistency against user-confirmed values.
- **End-to-End Sensitive Data Protection**: Extended sensitive-source scrubbing beyond raw vision outputs to derived step summaries, standardized template-based clarification questions, replanning prompts (`redactSensitiveTaskContext`), `StepArtifact`s, `recentBusinessObjects`, and checkpoints while keeping user-approved business records isolated in target APPs and requiring fresh one-time cloud egress on resume.
- **Programmatic Vision Version Isolation**: On `sourceId`/`visionVersion` drift after Camera re-analysis, programmatically purges stale ephemeral vision context, supersedes version-bound clarifications (`supersededByVersionChange`), and blocks duplicate creation (`VERSION_DRIFT_DUPLICATE_CONFIRMATION_REQUIRED`) or unauthorized overwrites of committed historical records (`VERSION_DRIFT_OVERWRITE_CONFIRMATION_REQUIRED`).
- **Verification Status**: **`CONDITIONAL PASS`** — **343 / 343 executed JVM tests PASS** (`0` failures, `20` live-cloud benchmarks skipped) + **35 / 35 Android API 35 emulator E2E tests PASS** (including `Phase08VisualMultiStepE2eTest` 2/2 + Logcat zero-leak audit). Live cloud/vision model joint execution and Xiaomi 15 Pro real-device interactive acceptance remain honestly **`PENDING`** awaiting user authorization and live API credentials. AI Camera feature development is now frozen pending final audit. See [0.8.1 closure report](AI_CAMERA_0_8_1_REPORT.md).

---

## PAOS AI Gallery 0.1 (`v0.1.0`, code 1) — Independent Smart Gallery Foundation — CONDITIONAL PASS (Automated JVM & API 35 Emulator E2E 100% PASS; Live Cloud & Xiaomi 15 Pro `PENDING`)

- **5th Independent Agent-Native APP (`com.paos.gallery` / `paos.gallery`)**: Read-only local photo browsing via Android `MediaStore` + System Photo Picker (`FULL_ACCESS`, `PARTIAL_ACCESS`, `DENIED`), date grouping, thumbnail grid, fullscreen pinch/double-tap zoom preview, photo metadata sheet, and independent `zh-CN`/`en`/`Follow System` localization via `:android:app-locale`. Never copies, modifies, or deletes user photos.
- **User-Confirmed Single-Photo Multimodal Understanding**: Independent `AndroidKeyStore` AES-256-GCM URL-bound API key storage (`GallerySecretStore`), HTTPS-only OpenAI-compatible multimodal client (`OpenAiGalleryVisionProvider`, zero auto-retry, redirect blocking, immediate `CancelSignal`), explicit two-step confirmation dialog before every upload (`960px` vs `1920px` goal-based resize), and fail-closed `GalleryVisionProtocol` parser.
- **Local Analysis DB & Honest Search**: Lightweight Room `gallery-data.db` storing version-bound analyses, analyzed-only text/tag search with explicit coverage disclosure, automatic invalidation on photo modification/deletion/access-revocation, and single/all record clearing.
- **AAP v0.1 Read-Only Q&A Handoff**: Exposes 5 auto-discovered tools (`gallery.get_capabilities`, `gallery.get_status`, `gallery.prepare_vision`, `gallery.get_vision_result` [`SENSITIVE_ONE_TIME_ONLY`], `gallery.cancel_task`), reusing `WAITING_HANDOFF` and live `GrantCheckProvider` revocation. Generic `VisionSourceRef.readOnlyEvidenceOnly` guard in `agent-core` enforces read-only visual Q&A in v0.1 without Gallery hardcoding.
- **Verification Status**: **`CONDITIONAL PASS`** — **`356 / 356` executed workspace JVM tests PASS** (`13` new Gallery/handoff tests, `0` failures, `20` live-cloud benchmarks skipped) + **`13 / 13` Android API 35 emulator instrumented tests PASS** (`GalleryAppInstrumentedTest` 5/5, `GalleryHandoffE2eTest` 1/1, `SameSignedCallerSecurityTest` Gallery rejection 1/1, plus Camera/Binder/Visual regression 6/6, bilingual cold-restart checks, static `aapt2`/`apksigner` audits, and Logcat zero-leak scan). Live cloud multimodal API runs and Xiaomi 15 Pro real-device testing remain **`PENDING`**. AI Camera remains frozen at `v0.8.1`. See [AI Gallery 0.1 report](AI_GALLERY_0_1_REPORT.md).
