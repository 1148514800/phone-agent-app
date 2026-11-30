# Personal Agent OS (PAOS) — `phone-agent-app`

**Phase 0: Transport-Agnostic AAP v0.1 Capability Infrastructure for Agent-Native Android APPs**

PAOS explores an Agent-native mobile architecture where AI Agents interact with independent apps via structured, permissioned, idempotent tool calls (**AAP v0.1**) rather than screenshots, accessibility scraping, or simulated GUI clicks.

Phase 0 delivers a minimal, real, end-to-end Android ecosystem consisting of:
1. **AAP v0.1 Protocol** (`protocol/`, `tests/conformance/`) — JSON-RPC 2.0 capability discovery (`app/describe`, `tools/list`) and tool execution (`tools/call`) with enforced JSON Schema validation, 64 KiB payload caps, and persistent write idempotency.
2. **Pure-JVM Protocol Core** (`android/protocol-core/`) — zero Android dependencies, includes `AapDispatcher`, `JsonSchemaValidator`, `AapTransport`, and `InMemoryAapTransport`.
3. **Binder Transport & Android Agent SDK** (`android/transport-binder/`, `android/agent-sdk/`) — minimal AIDL (`IAapService.aidl`), signature + UID + package + certificate SHA-256 verification.
4. **Phone Gateway & Phone Agent APK** (`android/phone-gateway/`, `android/phone-agent/`, `com.paos.phoneagent`) — scoped `<queries>` discovery (no `QUERY_ALL_PACKAGES`), default-deny permission manager (`notes.read`, `notes.write`), manual tool invocation console, and privacy-redacted local history.
5. **Independent Notes APK** (`android/apps/notes/`, `com.paos.notes`) — standalone Compose Notes APP with Room SQLite (`notes` + `idempotency_records` in atomic `@Transaction`) exposing `notes.create`, `notes.list`, and `notes.get`.

---

## Repository Structure

```text
phone-agent-app/
├── protocol/                  # AAP v0.1 spec (SPEC.md), JSON schemas, examples
├── tests/conformance/         # Cross-language JSON conformance test vectors
├── android/
│   ├── protocol-core/         # Pure Kotlin/JVM protocol engine & In-Memory transport
│   ├── transport-binder/      # Minimal AIDL + BinderAapTransport + cert/UID verifier
│   ├── agent-sdk/             # AgentAppRegistry & AgentAapService base Service
│   ├── phone-gateway/         # Discovery, permission store, call history, tool router
│   ├── phone-agent/           # Independent Phone Agent APK (com.paos.phoneagent)
│   └── apps/
│       ├── notes/             # Independent Notes APK (com.paos.notes)
│       └── untrusted-caller/  # Differently signed test APK for negative security tests
├── scripts/                   # Isolated macOS dev environment & build/test/emulator scripts
└── docs/                      # ARCHITECTURE.md, ENVIRONMENT.md, ROADMAP.md, PHASE0_REPORT.md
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

### 2. Build Both APKs

```bash
./scripts/build.sh
```

Built APK paths:
- **Phone Agent**: `android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk`
- **Notes**: `android/apps/notes/build/outputs/apk/debug/notes-debug.apk`
- **Untrusted Caller (Security Test)**: `android/apps/untrusted-caller/build/outputs/apk/debug/untrusted-caller-debug.apk`

### 3. Run Tests

```bash
# Pure-JVM protocol/conformance tests + Android JVM unit tests
./scripts/test.sh --jvm-only

# Full automated end-to-end acceptance suite on isolated Android 35 emulator
./scripts/e2e-verify.sh
```

### 4. Manual Emulator / Device Installation & Usage

> **Important Install Order**: Install **Phone Agent** first (it owns the signature-level permission `com.paos.permission.BIND_AGENT_APP`), then install **Notes**. Both APKs must be signed by the same local dev keystore (handled automatically by `./scripts/build.sh`).

```bash
# Start project-scoped emulator (use without --headless for interactive window)
./scripts/emulator.sh start

# Load isolated adb into current shell session and install in canonical order
source scripts/env.sh
SERIAL="$(./scripts/emulator.sh serial)"
adb -s "$SERIAL" install -r android/phone-agent/build/outputs/apk/debug/phone-agent-debug.apk
adb -s "$SERIAL" install -r android/apps/notes/build/outputs/apk/debug/notes-debug.apk
```

Interactive walkthrough:
1. Open **PAOS Phone Agent** -> tap **Rescan** (top-right) -> verify `PAOS Notes (paos.notes)` appears as `CONNECTED` with 3 tools (`notes.create`, `notes.list`, `notes.get`).
2. Try invoking `notes.create` before granting permission -> verify real `PERMISSION_DENIED` rejection.
3. Switch to the **Permissions** tab -> enable `notes.write` and `notes.read` for `paos.notes`.
4. Invoke `notes.create` with a title & content -> inspect structured JSON result (`noteId`, `title`, `createdAt`, `replayed: false`).
5. Tap **Execute** again with the same `idempotencyKey` -> verify `replayed: true` and identical `noteId` (no duplicate note). Change the title with the same key -> verify `IDEMPOTENCY_CONFLICT`.
6. Open **PAOS Notes** -> confirm the note appears immediately; tap **+** to create a manual note, then return to **PAOS Phone Agent** and invoke `notes.list` and `notes.get` to read it.
7. Stop the project emulator cleanly when finished: `./scripts/emulator.sh stop`.

---

## Documentation

- [AAP v0.1 Protocol Specification](protocol/SPEC.md)
- [System Architecture & Trust Boundaries](docs/ARCHITECTURE.md)
- [Isolated macOS Environment Guide](docs/ENVIRONMENT.md)
- [Phased Development Roadmap](docs/ROADMAP.md)
- [Phase 0 Acceptance Report](docs/PHASE0_REPORT.md)
- [Phase 0.1 (`v0.1.1`) Closure & Acceptance Report](docs/PHASE0_1_REPORT.md)
