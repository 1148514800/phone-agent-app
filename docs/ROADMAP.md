# Personal Agent OS (PAOS) — Phased Development Roadmap

## Phase 0 (`v0.1.0`) & Phase 0.1 (`v0.1.1`) — COMPLETED & APPROVED
Local Android capability infrastructure:
- AAP v0.1 JSON-RPC 2.0 protocol specification, schema validator, and cross-language conformance vectors (`protocol/`, `tests/conformance/`, `android/protocol-core`).
- Bounded Binder/AIDL transport (`transport-binder`), reusable `agent-sdk`, and `phone-gateway` with `TrustedAppIdentity` pinning, default-deny persisted permissions, and metadata-only call history.
- Independent `Phone Agent` APK and offline `Notes` APK (Room DB + atomic write idempotency).
- Reproducible isolated macOS project environment (`scripts/`).

---

## Phase 1 (`v0.2.0`) & Phase 1.1 (`v0.2.1`) — REMEDIATION COMPLETE (Pending User Multi-Note Real-Model Check)

Goal: Upgrade Phone Agent into a natural-language, multi-turn tool-calling mobile AI agent with strict security, write confirmation, write-cancellation/idempotency safety, unified data classification, and cross-provider/revocation privacy isolation.

- Pure-JVM `android/agent-core` (`AgentRuntime`, `ModelProvider`, narrow `AgentToolExecutor`, `ToolRegistry`, bound `ApprovalGate`, unified `DataClassification` egress policy, atomic Tool Calling context trimming, unresolved-write pause & same-key safe retry, `PendingWriteJournal`).
- Pure-JVM `android/model-openai-compatible` HTTPS Chat Completions adapter with Native Tool Calling, HTTP redirect blocking (`3xx`), case-preserving URL normalization, and 3-stage `testConnection()`.
- AndroidKeyStore AES-256-GCM path-case-preserving URL-bound API key storage & in-app model configuration UI.
- Chat-first Material 3 UI (`Chat` / `Apps` / `Settings` + isolated `AdvancedDebugConsole`) with `sessionGeneration` late-response guard and automatic session isolation on provider switch or cloud egress revocation.
- Minimal backward-compatible `outputDataClassification` declaration in `Notes` (`v0.1.1`, still zero `INTERNET`).
- **Gate Status**: **65 / 65 automated tests PASS** (`44` JVM/Mock-HTTP + `21` Android Binder/UI). Complete the user-operated multi-note real cloud model check on `v0.2.1` ([PHASE1_1_REPORT.md](PHASE1_1_REPORT.md#6-pending-user-verification-real-cloud-model-multi-note-e2e-v021)) before formally starting Phase 2.

---

## Phase 2 — Multi-App Ecosystem, Local/Hybrid Models & Cross-Device Bridge

Entry Criteria: Phase 1 Criterion M verified `PASS` against a real OpenAI-compatible cloud model.

- Additional first-party Agent-native APPs (e.g., `paos.tasks`, `paos.calendar`) built solely on `agent-sdk` without modifying `PhoneGateway` or `AgentRuntime`.
- Streaming model responses and optional local on-device `ModelProvider` / hybrid cloud-local routing.
- Authenticated HTTPS / mTLS LAN transport and optional end-to-end encrypted relay implementing `AapTransport` so Desktop Agents can invoke Phone APPs and Phone Agent can invoke Desktop Harnesses.
- Device pairing, certificate pinning, and device-scoped addressing (`deviceId + appId + toolName`) handled strictly at the Gateway layer.
- Stateless **MCP Adapter** exposing permitted phone tools to desktop MCP clients while preserving Gateway permissions, approval rules, and idempotency keys.
- Offline APPs (`Notes`, etc.) continue to require zero remote networking code or `INTERNET` permission.

---

## Phase 3 — Production Hardening & Ecosystem Tooling

- AAP v1.0 stabilization (protocol negotiation, pagination cursors, optional async job handles for long-running tools).
- Cross-language SDKs (TypeScript / Python) verified against the shared `tests/conformance/` vector suite.
- Hardware-backed Android Keystore attestation, scoped delegation tokens for Gateway-mediated app-to-app collaboration, and optional encrypted session persistence.
- Automated CI matrix running JVM conformance tests + headless ARM64/x86_64 emulator E2E suites.
