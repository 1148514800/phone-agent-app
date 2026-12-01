# Personal Agent OS (PAOS) — `phone-agent-app`

**Phase 2 (`v0.3.0`): Multi-APP Ecosystem (`PAOS Notes` + `PAOS Todo`), Durable Write-Safety & Cross-APP Agent Orchestration**

PAOS explores an Agent-native mobile architecture where AI Agents interact with independent apps via structured, permissioned, idempotent tool calls (**AAP v0.1**) rather than screenshots, accessibility scraping, or simulated GUI clicks.

Phase 2 proves multi-APP extensibility by adding a second independent offline Android APK (**PAOS Todo**, `com.paos.todo`) with **zero Todo-specific code** in `AgentRuntime`, `PhoneGateway`, or `Phone Agent`'s manifest:
1. **AAP v0.1 Protocol & Pure-JVM Core** (`protocol/`, `tests/conformance/`, `android/protocol-core/`) — JSON-RPC 2.0 capability discovery (`app/describe`, `tools/list`), tool execution (`tools/call`), backward-compatible `DataClassification` (`public`/`metadata`/`private_content`/`sensitive`), strict JSON Schema validation, and 64 KiB caps.
2. **Pure-JVM Generic Agent Runtime** (`android/agent-core/`) — multi-turn sequential Agent Loop (`AgentRuntime`), pluggable `ModelProvider`, narrow `AgentToolExecutor`, collision-free `ToolRegistry`, bound `ApprovalGate`, unified `DataClassification` cloud egress policy, durable restart-safe `PendingWriteJournal` write blocking, live tool definition consistency checks, and versioned `AgentSystemPrompt` (`v1.1.0`).
3. **OpenAI-Compatible Cloud Model Adapter** (`android/model-openai-compatible/`) — HTTPS-enforced Chat Completions adapter with Native Tool Calling, HTTP redirect blocking (`3xx`), path-case-preserving URL normalization, and 3-stage `testConnection()`.
4. **Binder Transport, Agent SDK & Phone Gateway** (`android/transport-binder/`, `android/agent-sdk/`, `android/phone-gateway/`) — bounded AIDL IPC distinguishing pre-dispatch vs. post-dispatch uncertainty (`OUTCOME_UNKNOWN`), signature + UID + package + cert SHA-256 verification, `TrustedAppIdentity` pinning, dual schema validation, and `GatewayAgentToolExecutor` isolation.
5. **Independent Phone Agent APK** (`android/phone-agent/`, `com.paos.phoneagent` `v0.3.0`) — Chat-first Material 3 UI (`Chat` / `Apps` / `Settings`), AndroidKeyStore AES-256-GCM URL-bound API key storage, per-APP local permission & cloud egress isolation, and guarded Advanced Debug Console.
6. **Independent Offline Business APKs** — **PAOS Notes** (`com.paos.notes` `v0.1.1`) and **PAOS Todo** (`com.paos.todo` `v0.1.0`), each in its own Android process with its own private Room SQLite database, atomic write idempotency, standalone Compose UI, and **zero `INTERNET` permission**.

---

## Repository Structure

```text
phone-agent-app/
├── protocol/                        # AAP v0.1 spec (SPEC.md), JSON schemas, examples
├── tests/conformance/               # Cross-language JSON conformance test vectors
├── android/
│   ├── protocol-core/               # Pure Kotlin/JVM protocol engine & In-Memory transport
│   ├── agent-core/                  # Pure Kotlin/JVM AgentRuntime, ModelProvider, ToolRegistry, Privacy/Approval
│   ├── model-openai-compatible/     # Pure Kotlin/JVM OpenAI-compatible HTTPS adapter (Native Tool Calling)
│   ├── transport-binder/            # Minimal AIDL + BoundedIpcExecutor + BinderAapTransport
│   ├── agent-sdk/                   # AgentAppRegistry & AgentAapService base Service
│   ├── phone-gateway/               # Discovery, identity pinning, permissions, GatewayAgentToolExecutor
│   ├── phone-agent/                 # Independent Phone Agent APK (com.paos.phoneagent, v0.3.0)
│   └── apps/
│       ├── notes/                   # Independent Offline Notes APK (com.paos.notes, zero INTERNET)
│       ├── todo/                    # Independent Offline Todo APK (com.paos.todo, zero INTERNET)
│       ├── untrusted-caller/        # Differently signed test APK for negative security tests
│       └── test-fixtures/           # Same-signed fixture APK for Binder/lifecycle/identity tests
├── scripts/                         # Isolated macOS dev environment & build/test/emulator scripts
└── docs/                            # Architecture, Runtime, Model Provider, Security/Privacy, Reports
```

---

## Quickstart (macOS Isolated Project Environment)

All project-specific dependencies (Temurin JDK 17, Android SDK 35, Command-line Tools, Emulator, ARM64 system image, Gradle cache, and local dev signing keystores) are installed strictly inside `PAOS_ENV_ROOT` (default: `.dev-env/`). No `sudo`, no Homebrew installs, and no changes to `~/.zshrc`.

### 1. Bootstrap Environment

```bash
# Review Android SDK terms (https://developer.android.com/studio/terms) and bootstrap:
./scripts/bootstrap.sh --accept-licenses

# Verify environment & isolation
./scripts/doctor.sh
```

> Override the isolated environment root with `PAOS_ENV_ROOT=/your/path ./scripts/bootstrap.sh --accept-licenses` or `--env-root /your/path`.

### 2. Build Official APKs

```bash
./scripts/build.sh
```

Built APK paths:
- **Phone Agent (`v0.3.0`)**: `android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk`
- **Notes (`v0.1.1`, offline)**: `android/apps/notes/build/outputs/apk/debug/notes-debug.apk`
- **Todo (`v0.1.0`, offline)**: `android/apps/todo/build/outputs/apk/debug/todo-debug.apk`
- **Untrusted Caller (Security Test)**: `android/apps/untrusted-caller/build/outputs/apk/debug/untrusted-caller-debug.apk`

### 3. Run Automated Tests

```bash
# Pure-JVM protocol, Agent Runtime, Mock HTTP model provider & Android JVM unit tests (48 tests)
./scripts/test.sh --jvm-only

# Full automated E2E suite on dedicated Android 35 emulator: Phase 0 + 0.1 + 1 + 1.1 + 2 (30 tests)
./scripts/e2e-verify.sh
```

### 4. Manual Emulator / Device Installation & Walkthrough

> **Important Install Order**: Install **Phone Agent** first (it owns the signature-level permission `com.paos.permission.BIND_AGENT_APP`), then install **Notes**. Both APKs must be signed by the same local dev keystore (handled automatically by `./scripts/build.sh`).

```bash
# Start project-scoped emulator (omit --headless for interactive window)
./scripts/emulator.sh start

# Load isolated adb into current shell session and install in canonical order
source scripts/env.sh
SERIAL="$(./scripts/emulator.sh serial)"
adb -s "$SERIAL" install -r android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk
adb -s "$SERIAL" install -r android/apps/notes/build/outputs/apk/debug/notes-debug.apk
adb -s "$SERIAL" install -r android/apps/todo/build/outputs/apk/debug/todo-debug.apk
```

Interactive Phase 1 walkthrough:
1. Open **PAOS Phone Agent** -> switch to **Settings** -> configure your HTTPS OpenAI-compatible **Provider Name**, **API Base URL**, **Model ID**, and **API Key** -> tap **Save Configuration** -> tap **Test Connection** to verify Network/TLS, Auth, and Native Tool Calling.
2. Switch to **Apps** -> verify `PAOS Notes (paos.notes)` is `CONNECTED` -> toggle **Local App Permissions** (`notes.read`, `notes.write`) and **Cloud Data Egress** (`cloud.egress.summary`, `cloud.egress.content`) independently.
3. Switch to **Chat** -> ask a general question (no tools called), ask to create a note (confirm via the **Write Approval** dialog -> verify in **PAOS Notes**), or ask to read/summarize notes (observe default-deny **Cloud Data Egress** protection).
4. Manual Phase 0 tool & schema inspection remains available under **Settings -> Open Advanced Debug Console** (isolated from Agent Runtime).
5. Stop the project emulator cleanly when finished: `./scripts/emulator.sh stop`.

---

## Documentation

- [AAP v0.1 Protocol Specification](protocol/SPEC.md)
- [System Architecture & Trust Boundaries](docs/ARCHITECTURE.md)
- [Agent Runtime Architecture (`agent-core`)](docs/AGENT_RUNTIME.md)
- [Model Provider & OpenAI-Compatible Adapter](docs/MODEL_PROVIDER.md)
- [Agent System Prompt (`v1.1.0`)](docs/AGENT_SYSTEM_PROMPT.md)
- [Agent-Native APP Development Guide](docs/APP_DEVELOPMENT_GUIDE.md)
- [PAOS Todo APP Specification](docs/TODO_APP.md)
- [Phase 1 Security & Privacy Model](docs/SECURITY_AND_PRIVACY.md)
- [Isolated macOS Environment Guide](docs/ENVIRONMENT.md)
- [Phased Development Roadmap](docs/ROADMAP.md)
- [Phase 0 Acceptance Report](docs/PHASE0_REPORT.md)
- [Phase 0.1 (`v0.1.1`) Closure & Acceptance Report](docs/PHASE0_1_REPORT.md)
- [Phase 1 (`v0.2.0`) Acceptance & Delivery Report](docs/PHASE1_REPORT.md)
- [Phase 1.1 (`v0.2.1`) Closure & Remediation Report](docs/PHASE1_1_REPORT.md)
- [Phase 2 (`v0.3.0`) Acceptance & Delivery Report](docs/PHASE2_REPORT.md)
