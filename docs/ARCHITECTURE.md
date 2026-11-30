# Personal Agent OS (PAOS) — Phase 0 Architecture

## 1. Architectural Overview

PAOS replaces brittle GUI automation (screenshots, accessibility scraping, simulated clicks) with a structured, transport-agnostic capability protocol (**AAP v0.1**). In Phase 0, two independent Android APKs (`com.paos.phoneagent` and `com.paos.notes`) communicate across process boundaries over Android Binder/AIDL while keeping protocol logic, application business logic, and transport concerns strictly decoupled.

```
+-------------------------------------------------------------------+
|               PAOS Phone Agent (com.paos.phoneagent)              |
|  +-----------------------+     +-------------------------------+  |
|  | Compose Debug Console | --> |         PhoneGateway          |  |
|  | (Apps / Perms / Logs) |     | - App discovery & trust check |  |
|  +-----------------------+     | - Default-deny PermissionStore|  |
|                                | - Tool routing & redaction    |  |
|                                +---------------+---------------+  |
|                                                | AapTransport     |
|                                +---------------+---------------+  |
|                                |       BinderAapTransport      |  |
|                                +---------------+---------------+  |
+------------------------------------------------|------------------+
                                                 | Binder IPC (IAapService)
                                                 | Signature perm + UID/Pkg/Cert check
+------------------------------------------------|------------------+
|                   PAOS Notes (com.paos.notes)  v                  |
|  +-----------------------+     +-------------------------------+  |
|  | Compose Notes UI      |     |       NotesAgentService       |  |
|  | (Manual create/view)  |     |  (extends AgentAapService)    |  |
|  +-----------+-----------+     +---------------+---------------+  |
|              |                                 | AapDispatcher    |
|              |                 +---------------+---------------+  |
|              |                 |      NotesToolsFactory        |  |
|              |                 | (notes.create / list / get)   |  |
|              |                 +---------------+---------------+  |
|              v                                 v                  |
|  +-------------------------------------------------------------+  |
|  |          NotesRepository (Shared Business Logic)            |  |
|  |  Single Room @Transaction: notes + idempotency_records      |  |
|  +-----------------------------+-------------------------------+  |
|                                v                                  |
|                     SQLite / Room (paos_notes.db)                 |
+-------------------------------------------------------------------+
```

---

## 2. Module Responsibilities

| Module | Platform Dependency | Responsibility |
|---|---|---|
| `protocol/` | None | AAP v0.1 normative specification (`SPEC.md`), JSON Schema definitions, example exchanges. |
| `android/protocol-core` | Pure Kotlin / JVM | JSON-RPC 2.0 codec, 64 KiB payload limits, AAP v0.1 JSON Schema validator, canonical JSON SHA-256 hashing, `AapDispatcher`, `AapTransport` interface, `InMemoryAapTransport`, `AapConformanceRunner`. |
| `android/transport-binder` | Android | Minimal `IAapService.aidl`, `PackageIdentityVerifier`, `BoundedIpcExecutor` (bounded daemon pool + semaphore ensuring prompt `EXECUTION_TIMEOUT`), generation-tokenized `BinderAapTransport` (explicit `ComponentName` bind, late-callback safety, single rebind on `DeadObjectException`). |
| `android/agent-sdk` | Android | Reusable `AgentAppRegistry` builder and `AgentAapService` base `Service` enforcing per-call Binder caller verification (UID + package allowlist `com.paos.phoneagent` + pinned certificate SHA-256). |
| `android/phone-gateway` | Android (core router is transport-agnostic) | Scoped `<queries>` discovery, `TrustedAppIdentity` (`deviceId|transportKind|principalId|appId`) permission binding, `AppIdentityRegistryStore` owner pinning & `IDENTITY_CONFLICT` quarantine, metadata-only `CallHistoryStore`, `PhoneGateway` router (sole `callTool` production entry point). |
| `android/phone-agent` | Android APK (`com.paos.phoneagent`) | Owns `com.paos.permission.BIND_AGENT_APP` signature permission; Material 3 Compose Gateway & Tool Console UI. |
| `android/apps/notes` | Android APK (`com.paos.notes`) | Independent Agent-native Notes APP with Room DB (`notes`, `idempotency_records`), Compose manual UI, and `NotesAgentService`. |
| `android/apps/untrusted-caller` | Android Test APK (`com.paos.untrusted.caller`) | Signed with a separate untrusted keystore (`paos-untrusted-test.jks`) to verify OS-level signature permission rejection and Gateway untrusted-service filtering. |
| `android/apps/test-fixtures` | Android Test APK (`com.paos.test.fixtures`) | Signed with first-party dev key; used strictly during Phase 0.1 E2E verification for same-signed non-Gateway caller rejection, duplicate `appId` conflict, real Binder slow-response timeout + idempotent retry, and malformed Binder response rejection. |
| `tests/conformance` | Language-agnostic JSON | Fixed AAP v0.1 conformance vectors executed identically against `InMemoryAapTransport` (JVM) and `BinderAapTransport` (Android). |

Adding a new Agent-native APP requires implementing `AgentAapService` and registering its tools with `AgentAppRegistry`. **Phone Gateway requires zero tool-routing code changes.**

---

## 3. End-to-End Call Flow

1. **Discovery**: `AndroidPackageEndpointDiscovery` queries `com.paos.action.AAP_SERVICE` via Android `<queries>`. Before binding or trusting any manifest, `PackageIdentityVerifier.verifyTargetApp` checks that the candidate package's signing certificate matches Phone Agent's own first-party certificate (and build-time pinned SHA-256). Untrusted services are placed in `rejectedEndpoints` and never bound.
2. **Capability Handshake & Identity Pinning**: `PhoneGateway.rescanApps()` binds explicitly via `ComponentName`, sends `app/describe` and `tools/list`, enforces `describe.appId == toolsList.appId`, and validates all declared tool schemas against the supported AAP v0.1.1 keyword allowlist. Once uniquely bound, `(deviceId, appId)` is pinned to `principalId` (`pkg=<pkg>;cert=<sha256>`) in `AppIdentityRegistryStore`. Any colliding or identity-changed endpoint claiming the same `appId` is quarantined as `IDENTITY_CONFLICT` and never overwrites routing or inherits permissions.
3. **Authorization Check**: Production `PhoneGateway` exposes only `callTool(...)` (no raw permission-override entry point). Before crossing Binder, `PhoneGateway` checks `PermissionStore` keyed by `TrustedAppIdentity.grantScopeKey` (`deviceId|transportKind|principalId|appId`, default DENY). Revocation takes effect immediately for all subsequent calls; calls already in flight across Binder are not forcibly cancelled mid-transaction.
4. **Bounded Binder IPC & Provider-Side Verification**: `BinderAapTransport` dispatches synchronous `IAapService.execute()` calls onto `BoundedIpcExecutor` (4-thread daemon pool + `Semaphore`) with generation-tokenized `ServiceConnection` callbacks so timeouts return `EXECUTION_TIMEOUT` promptly and late callbacks cannot corrupt newer binds. On every IPC call, `AgentAapService` inspects `Binder.getCallingUid()`, verifies exact package equality (`com.paos.phoneagent`) AND pinned signing certificate SHA-256 before invoking `AapDispatcher`.
5. **Protocol & Schema Enforcement**: `AapDispatcher` checks payload size (`<= 64 KiB`), JSON-RPC 2.0 structure, `protocolVersion`, tool existence, `requiredPermissions`, `idempotencyKey` format (for write tools), and strict `inputSchema` compliance (using unified `AapJsonNumbers` with zero silent default fallbacks).
6. **Atomic Business Execution**: For `notes.create`, `NotesRepository.createNoteIdempotent` executes inside a single Room `database.withTransaction`:
   - Lookup `(callerId, toolName, idempotencyKey)` in `idempotency_records`.
   - Same `requestHash` -> replay saved JSON output (`replayed: true`), zero duplicate note rows.
   - Different `requestHash` -> throw `IDEMPOTENCY_CONFLICT`, zero database changes.
   - New key -> insert into `notes` AND `idempotency_records` atomically.
7. **Strict Client Validation & Privacy-Safe History**: `AapClient` validates response size (`<= 64 KiB`), exact response `id`, strict `result`/`error` mutual exclusion, `protocolVersion`, and `toolName`. `PhoneGateway` persists only privacy-safe metadata (`toolName`, `timestampIso`, `argumentKeys`, `success`, `errorCode`, `errorType`, `replayed`, `durationMs`) in `CallHistoryStore` — never argument values or raw provider error messages.

---

## 4. Trust Boundaries and Security Model

### Custom Permission Ownership and Install Order

- **Owner**: `com.paos.phoneagent` declares `<permission android:name="com.paos.permission.BIND_AGENT_APP" android:protectionLevel="signature" />` and `<uses-permission android:name="com.paos.permission.BIND_AGENT_APP" />`.
- **Consumer / Protected Service**: `com.paos.notes` applies `android:permission="com.paos.permission.BIND_AGENT_APP"` on `NotesAgentService`.
- **Canonical Install Order**: Install `phone-agent-debug.apk` first, then `notes-debug.apk`. Both APKs must be signed by the same project development keystore (`paos-dev.jks`).

### Defense-in-Depth Against Same-Signed Sibling Bypass

Android signature permissions alone allow any app signed with the same key to hold `BIND_AGENT_APP`. To prevent an arbitrary same-signed sibling app from bypassing Phone Gateway's user-consent boundary, `AgentAapService` explicitly verifies on **every** Binder call that `callingUid` resolves exclusively to `com.paos.phoneagent` AND matches the pinned signing certificate SHA-256.

### Explicit Security Invariants

- No Root, no Accessibility Service, no `QUERY_ALL_PACKAGES`, no Internet permission in either APK.
- No arbitrary SQL, shell command, or code execution tools.
- No network ports or unauthenticated HTTP servers.
- Self-asserted caller identity inside JSON payloads is ignored.
- Private note bodies are never written to Logcat or unredacted call history.
- Development keystores and signing credentials reside strictly under gitignored `PAOS_ENV_ROOT/keystores/`.

---

## 5. Notes Room Database Schema

Database file: `paos_notes.db` (private to `com.paos.notes`).

### Table `notes`

| Column | Type | Constraints |
|---|---|---|
| `noteId` | TEXT | PRIMARY KEY (UUID) |
| `title` | TEXT | NOT NULL (1..200 chars, non-blank) |
| `content` | TEXT | NOT NULL (0..16384 chars) |
| `createdAtEpochMs` | INTEGER | NOT NULL (ordering key) |
| `createdAtIso` | TEXT | NOT NULL (ISO-8601 UTC) |
| `updatedAtIso` | TEXT | NOT NULL (ISO-8601 UTC) |

### Table `idempotency_records`

| Column | Type | Constraints |
|---|---|---|
| `callerId` | TEXT | Composite PK (1/3) — transport-verified caller identity |
| `toolName` | TEXT | Composite PK (2/3) — e.g. `notes.create` |
| `idempotencyKey` | TEXT | Composite PK (3/3) — 8..128 chars `[A-Za-z0-9._:-]` |
| `requestHash` | TEXT | NOT NULL — SHA-256 of canonicalized arguments JSON |
| `responseJson` | TEXT | NOT NULL — persisted AAP tool output JSON |
| `createdAtEpochMs` | INTEGER | NOT NULL |

---

## 6. Cross-Device Extensibility Boundaries (Future Phases)

Phase 0 intentionally implements only local on-device Binder IPC, while locking in the clean architectural seams needed for future phases without touching app business logic (`NotesRepository` / `NotesToolsFactory`):

1. **Transport Swappability (`AapTransport`)**: `PhoneGateway` routes exclusively through `AapTransport.sendRaw(...)`. Future transports (`HttpsAapTransport`, `RelayAapTransport`, or reverse WebSocket tunnel) can implement `AapTransport` or expose `PhoneGateway` remotely without altering `protocol-core` or any PAOS APP.
2. **Stable Logical Identity**: Tools are addressed by `(appId, toolName)` (e.g. `paos.notes` / `notes.create`), never solely by Android package name. In Phase 2+, device addressing becomes `(deviceId, appId, toolName)` handled entirely at the Gateway routing layer.
3. **Remote Auth & Consent Stay in Gateway**: Mutual TLS / device pairing / OAuth tokens / remote permission policies live in Phone Gateway and Desktop Gateway. Individual Android APPs (`Notes`, `Tasks`, `Calendar`) continue trusting only their local verified Phone Gateway over Binder.
4. **MCP Adapter Boundary**: Because AAP v0.1 mirrors capability discovery (`app/describe`, `tools/list`) and JSON-Schema tool invocation (`tools/call`), a thin stateless **MCP Adapter** on desktop or phone can translate external MCP `tools/list` / `tools/call` into Gateway AAP requests (`deviceId.appId.toolName`) while enforcing Gateway permissions and idempotency keys.
