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

## Phase 3 (`v0.4.0`) — CORE ENGINEERING COMPLETE (User Validation Pending for Criteria O & P)

Goal: Establish secure bidirectional LAN interconnect between Mac and Android using unified AAP v0.1, mutual TLS (mTLS) pinned-certificate device pairing, a unified `SecureToolExecutor`, Desktop Gateway, Mac CLI, Phone Gateway network service, and Devices UI.

- Pre-hardening: unified `SecureToolExecutor` across Phone Agent, Manual Debug Console, Paired Mac RPC, and Safe Retry; Notes free-text tools unified under `private_content`; Todo transactional conditional completion fix (`AND status != 'completed'`).
- New pure-JVM modules shared across Mac & Android: `:network-core` (device identity, EC P-256 X.509 v3 cert builder, pairing bundles, 3-layer stores, `DeviceProtocol`), `:transport-https` (strict TLSv1.2/TLSv1.3 mTLS server/client with SHA-256 + DER pinning, `CompositeDeviceToolExecutor`), `:desktop-gateway` (`paos.desktop` read-only demo provider isolated in `$PAOS_ENV_ROOT/desktop`), and `:desktop-cli` (`./scripts/desktop.sh`).
- Android extensions: `AndroidKeyStore` EC P-256 device identity, default-OFF foreground `PhoneNetworkServer`, new **Devices** tab, shared cross-tab write approval & cross-device egress modals, and explicit device origin display in Chat & Approval UI.
- **Gate Status**: **106 / 106 automated tests PASS** (`72` JVM/unit/real-mTLS + `34` Android Binder/UI/real bidirectional Mac-emulator E2E); Criteria **A–N, Q, R = PASS**; Criteria **O** (physical Android Wi-Fi LAN) and **P** (real cloud model Scenario C) marked **`BLOCKED`** pending user hardware/credentials (see [`docs/PHASE3_REPORT.md`](PHASE3_REPORT.md)).

---

## Phase 4 (Planned) — Ecosystem Tooling, MCP Adapter & Advanced Capabilities

Entry Criteria: Phase 3 user validation of Criteria **O** and **P** completed.

- Stateless **MCP Adapter** exposing permitted tools to desktop MCP clients while preserving Gateway permissions, approval rules, and idempotency keys.
- Mac Keychain / Secure Enclave private key backing, optional QR/mDNS assisted pairing UX, and additional Desktop/Phone capability providers.
- Streaming model responses, optional local on-device `ModelProvider` / hybrid routing, and additional offline first-party APPs (Calendar, Finance, Fitness).
