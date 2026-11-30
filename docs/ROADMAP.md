# Personal Agent OS (PAOS) — Phased Development Roadmap

## Phase 0 (Current) — Local Android Capability Infrastructure

Goal: Prove transport-agnostic AAP v0.1 protocol, Agent SDK, Binder IPC, trust boundaries, permissions, and persistent idempotency with two independent Android APKs.

- AAP v0.1 JSON-RPC 2.0 protocol specification, schema validator, and cross-language conformance vectors.
- Pure-JVM `protocol-core` + `InMemoryAapTransport`.
- Android `transport-binder` (minimal AIDL) + `agent-sdk` + `phone-gateway`.
- Independent `Phone Agent` APK (Gateway & Tool Console) and `Notes` APK (Room DB + atomic idempotency).
- Reproducible, isolated macOS project-level development environment (`scripts/bootstrap.sh`, `emulator.sh`, etc.).
- No LLM integration, no chat UI, no remote desktop connectivity.

## Phase 1 — On-Device Agent Runtime & Multi-App Ecosystem

Goal: Connect real LLM reasoning (cloud / local / hybrid) to Phone Gateway and add a second & third Agent-native APP to validate zero-change Gateway extensibility.

- Plug-in Model Harness abstraction (cloud APIs + local on-device runtime) strictly decoupled from Gateway and APPs.
- Interactive chat/task UI in Phone Agent with explicit human-in-the-loop approval prompts for write/destructive tools.
- Additional first-party APPs (e.g. `paos.tasks`, `paos.calendar`) built solely on `agent-sdk` without modifying Gateway routing.
- Fine-grained audit log & per-invocation approval modes (deny / ask once / allow).
- App-to-app collaboration mediated through Phone Gateway (with scoped delegation tokens).

## Phase 2 — Cross-Device Bridge (Desktop Agent <-> Phone Gateway)

Goal: Allow Desktop Agents to invoke Phone APPs and Phone Agent to invoke Desktop Harnesses/models securely.

- Authenticated HTTPS / mTLS local LAN transport and optional end-to-end encrypted relay transport implementing `AapTransport`.
- Device pairing, certificate pinning, and device-scoped addressing (`deviceId + appId + toolName`) handled in Gateway.
- Stateless **MCP Adapter** exposing permitted phone tools to desktop MCP clients (e.g. IDE/desktop coding agents) with automatic idempotency key generation and Gateway consent checks.
- Notes and other Android APPs remain unchanged — zero remote networking code inside individual APPs.

## Phase 3 — Production Hardening & Ecosystem Tooling

- AAP v1.0 stabilization (protocol negotiation, pagination cursors, optional async job handles for long-running tools).
- Cross-language SDKs (TypeScript / Python) verified against the shared `tests/conformance/` vector suite.
- Hardware-backed Android Keystore attestation and scoped session grants.
- Automated CI matrix running JVM conformance tests + headless ARM64/x86_64 emulator E2E suites.
