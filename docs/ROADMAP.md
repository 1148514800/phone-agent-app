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

## Phase 2 (`v0.3.0`) — IMPLEMENTED (Pending User Real-Model Criterion O Verification)

Goal: Validate true multi-APP extensibility and cross-APP Agent collaboration (`Notes <-> Todo`) with zero app-specific hardcoding in `AgentRuntime` or `PhoneGateway`, plus Phase 1.1 P1 pre-hardening.

- P1 pre-hardening: durable post-restart `PendingWriteJournal` write blocking (`am force-stop` verified), pre-dispatch vs. post-dispatch Binder failure uncertainty (`DeadObjectException` commit-then-crash verified), pre-egress local write confirmation recording, and live tool definition consistency checks.
- Independent offline **PAOS Todo** APK (`com.paos.todo` / `paos.todo`, private `paos_todo.db`, standalone Compose UI, 4 AAP tools with strict `DataClassification` & atomic idempotency).
- Generic multi-APP discovery, per-APP permission & cloud egress isolation, generic `AgentSystemPrompt` (`v1.1.0`), and [`docs/APP_DEVELOPMENT_GUIDE.md`](APP_DEVELOPMENT_GUIDE.md).
- **Gate Status**: **78 / 78 automated tests PASS** (`48` JVM/Mock-HTTP + `30` Android Binder/Room/UI). Criterion O (live real cloud LLM cross-APP collaboration) is `BLOCKED` pending user execution on `v0.3.0` APKs ([PHASE2_REPORT.md](PHASE2_REPORT.md#7-hands-on-guide-real-cloud-model-cross-app-verification-criterion-o)).

---

## Phase 3 — Cross-Device Bridge (Desktop <-> Phone), Hybrid Models & Ecosystem Tooling

Entry Criteria: Phase 2 Criterion O verified `PASS` against a real OpenAI-compatible cloud model.

- Authenticated HTTPS / mTLS LAN transport and optional end-to-end encrypted relay implementing `AapTransport` so Desktop Agents can invoke Phone APPs and Phone Agent can invoke Desktop Harnesses.
- Device pairing, certificate pinning, and device-scoped addressing (`deviceId + appId + toolName`) handled strictly at the Gateway layer.
- Stateless **MCP Adapter** exposing permitted phone tools to desktop MCP clients while preserving Gateway permissions, approval rules, and idempotency keys.
- Streaming model responses, optional local on-device `ModelProvider` / hybrid routing, and additional first-party APPs (Calendar, Finance, Fitness) following [`docs/APP_DEVELOPMENT_GUIDE.md`](APP_DEVELOPMENT_GUIDE.md).
- Offline APPs (`Notes`, `Todo`, etc.) continue to require zero remote networking code or `INTERNET` permission.
