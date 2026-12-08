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

## Phase 4 (Planned) — Ecosystem Tooling, MCP Adapter & Advanced Capabilities

Entry Criteria: Phase 3 user validation of Criteria **O** and **P** completed.

- Stateless **MCP Adapter** exposing permitted tools to desktop MCP clients while preserving Gateway permissions, approval rules, and idempotency keys.
- Mac Keychain / Secure Enclave private key backing, optional QR/mDNS assisted pairing UX, and additional Desktop/Phone capability providers.
- Streaming model responses, optional local on-device `ModelProvider` / hybrid routing, and additional offline first-party APPs (Calendar, Finance, Fitness).
