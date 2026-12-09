# Personal Agent OS (PAOS) — System Architecture (Phase 0 -> Phase 3.7 `v0.4.7`)

## 1. Architectural Overview

PAOS replaces brittle GUI automation (screenshots, accessibility scraping, simulated clicks) with a structured, transport-agnostic capability protocol (**AAP v0.1**). Independent Android APKs (`com.paos.phoneagent`, `com.paos.notes`, `com.paos.todo`, `com.paos.calendar`) communicate locally over Binder/AIDL, and extend bidirectionally to **Mac Desktop Gateway / Mac CLI** over **Mutual TLS (mTLS) HTTPS** using the exact same AAP v0.1 schemas and a single unified **`SecureToolExecutor`**.

- **Unified Tool Execution Layer (`SecureToolExecutor`)**: Phone Agent LLM (`AgentRuntime`), Manual Debug Console (`AdvancedDebugConsoleScreen`), Paired Mac remote requests (`PhoneNetworkServer`), and Safe Retries all pass through ONE `SecureToolExecutor` instance enforcing write serialization (`writeMutex`), durable `PendingWriteJournal`, live tool consistency checks, user write approval with timeout/cancellation, and server-namespaced idempotency keys.
- **Cross-Device Unification (`CompositeDeviceToolExecutor`)**: Local Android Binder apps and paired remote Mac tools (`paos.desktop`) register side-by-side in `ToolRegistry` via `AgentAppTrustRef(deviceId, transportKind, principalId, appId, appName, deviceName)` without any app-specific or Mac-specific Agent Loop hardcoding.
- **Offline Business APKs Preserved**: `PAOS Notes`, `PAOS Todo`, and `PAOS Calendar` (`v0.1.1`) remain strictly offline with **zero `INTERNET` permission** (and zero system calendar permissions for Calendar) and independent Room SQLite databases.
- **Phase 3.4 Streaming, Live Events, Encrypted History & Voice Input**: `OpenAiCompatibleModelProvider` streams SSE deltas & multi-chunk `tool_calls` into `AgentRuntime.events: SharedFlow<AgentRunEvent>`; `BUSINESS_REJECTED` (`-32009`) separates transport success from business write failure generically across `protocol-core`, `network-core`, `SecureToolExecutor`, and `AgentRuntime`; `paos_sessions.db` persists display history using `AndroidKeyStore` AES-256-GCM; and `VoiceInputController` provides privacy-safe composer dictation.
- **Phase 3.5 Proactive Scheduled Tasks (`v0.4.5`)**: Reuses the single shared `AgentRuntime` (constrained via `AgentRunExecutionPolicy`) and `RunCoordinator` across Manual Chat, deterministic offline Local Rule tasks (`LocalRuleTaskExecutor`), and read-only AI scheduled tasks (`ProactiveTaskEngine`), backed by AndroidX `WorkManager`, `ScheduleCalculator` (strict IANA/DST), encrypted `paos_proactive.db`, and privacy-safe `TaskNotificationManager`.
- **Phase 3.6 Long-Term Memory Engine (`v0.4.6`)**: Introduces decoupled pure-JVM `:android:memory-core` (`MemoryModels`, `MemorySecretGuard`, `MemoryExtractor`, `DeterministicLocalMemoryRetriever`, `MemoryPolicy`, `MemoryContextBuilder`, `MemoryLifecycleManager`) plus dedicated AndroidKeyStore AES-256-GCM encrypted `paos_memory.db` (`RoomMemoryRepository`) with strict foreground-cloud vs. background-task grant isolation and provenance-tracked revocation cleanup across `paos_sessions.db` (`v3`) and `paos_proactive.db` (`v2`).
- **Phase 3.7 On-Device LLM & Hybrid Intelligence (`v0.4.7`)**: Extends the unified `ModelProvider` abstraction (`ModelProviderKind`, `ToolCallingSupport`, `ModelCapabilities`, `ModelAvailabilityState`) with a real on-device backend powered by **Google LiteRT-LM (`0.8.0`)** (`LocalInferenceEngine`, `LiteRtLmInferenceEngine`, `LocalModelManager`, `LiteRtLocalModelProvider`) running `Qwen2.5-1.5B-Instruct` completely offline in app-private storage (zero weights bundled in APK), plus a pure-JVM **`HybridModelRouter`** (`CLOUD` / `LOCAL` / `AUTO` / `LOCAL_FIRST`) coordinating Rule-based -> On-device LLM -> Cloud LLM inside the single shared `AgentRuntime` and `SecureToolExecutor`.

See also:
- [On-Device LLM Runtime (`docs/ON_DEVICE_LLM.md`)](ON_DEVICE_LLM.md)
- [Hybrid Model Router (`docs/HYBRID_ROUTER.md`)](HYBRID_ROUTER.md)
- [Long-Term Memory Engine (`docs/MEMORY_ENGINE.md`)](MEMORY_ENGINE.md)
- [Long-Term Memory Security & Policy (`docs/MEMORY_POLICY.md`)](MEMORY_POLICY.md)
- [Proactive Agent & Scheduled Tasks (`docs/PROACTIVE_AGENT.md`)](PROACTIVE_AGENT.md)
- [Android Task Scheduler & DST Semantics (`docs/TASK_SCHEDULER.md`)](TASK_SCHEDULER.md)
- [Streaming Model & Real-Time Events (`docs/STREAMING_MODEL.md`)](STREAMING_MODEL.md)
- [Encrypted Local Session Management & Voice Input (`docs/SESSION_MANAGEMENT.md`)](SESSION_MANAGEMENT.md)
- [Cross-Device Network Protocol (`docs/DEVICE_PROTOCOL.md`)](DEVICE_PROTOCOL.md)
- [Mac Desktop Gateway & CLI (`docs/DESKTOP_GATEWAY.md`)](DESKTOP_GATEWAY.md)
- [Secure Device Pairing & Trust Model (`docs/DEVICE_PAIRING.md`)](DEVICE_PAIRING.md)

```
+-------------------------------------------------------------------------+
|               PAOS Phone Agent (com.paos.phoneagent v0.2.0)             |
|                                                                         |
|  +---------------------------+     +---------------------------------+  |
|  | Material 3 Chat-First UI  |     | ModelConfigStore +              |  |
|  | (Chat / Apps / Settings / |---->| KeystoreSecretStore (AES-GCM)   |  |
|  |  Isolated Debug Console)  |     | + SharedPrefsCloudEgressStore   |  |
|  +-------------+-------------+     +----------------+----------------+  |
|                |                                    |                   |
|                v                                    v                   |
|  +---------------------------+     +---------------------------------+  |
|  | AgentSessionController    |---->| OpenAiCompatibleModelProvider   |====(HTTPS/TLS)==> [Cloud LLM]
|  |  -> AgentRuntime (JVM)    |     | (Native Tool Calling, 3-stage   |  |
|  |     - ToolRegistry        |     |  testConnection, strict HTTPS)  |  |
|  |     - ApprovalGate        |     +---------------------------------+  |
|  |     - CloudEgressPolicy   |                                          |
|  +-------------+-------------+                                          |
|                | Restricted AgentToolExecutor (listAuthorized/execute)  |
|                v                                                        |
|  +-------------------------------------------------------------------+  |
|  | GatewayAgentToolExecutor  -->  PhoneGateway                       |  |
|  | - Scoped <queries> discovery & TrustedAppIdentity pinning         |  |
|  | - Default-deny PermissionStore + dual input/outputSchema check    |  |
|  | - Metadata-only CallHistoryStore                                  |  |
|  +---------------------------------+---------------------------------+  |
|                                    | AapTransport                       |
|  +---------------------------------+---------------------------------+  |
|  | BinderAapTransport + BoundedIpcExecutor (semaphore + cancel safe) |  |
|  +---------------------------------+---------------------------------+  |
+------------------------------------|------------------------------------+
                                     | Binder IPC (IAapService)
                                     | Signature perm + UID/Pkg/Cert SHA-256
+------------------------------------|------------------------------------+
|                   PAOS Notes (com.paos.notes — ZERO INTERNET)           |
|  +-----------------------+     +-------------------------------+        |
|  | Compose Notes UI      |     |       NotesAgentService       |        |
|  | (Manual create/view)  |     |  (extends AgentAapService)    |        |
|  +-----------+-----------+     +---------------+---------------+        |
|              |                                 | AapDispatcher          |
|              |                 +---------------+---------------+        |
|              |                 |      NotesToolsFactory        |        |
|              |                 | (notes.create / list / get)   |        |
|              |                 +---------------+---------------+        |
|              v                                 v                        |
|  +-------------------------------------------------------------+        |
|  |          NotesRepository (Shared Business Logic)            |        |
|  |  Single Room @Transaction: notes + idempotency_records      |        |
|  +-----------------------------+-------------------------------+        |
|                                v                                        |
|                     SQLite / Room (paos_notes.db)                       |
+-------------------------------------------------------------------------+
```

---

## 2. Module Responsibilities

| Module | Platform Dependency | Responsibility |
|---|---|---|
| `protocol/` | None | AAP v0.1 normative specification (`SPEC.md`), JSON Schema definitions, example exchanges. |
| `android/protocol-core` | Pure Kotlin / JVM | JSON-RPC 2.0 codec (incl. `error.code` <-> `error.data.errorType` consistency), 64 KiB payload limits, AAP v0.1 JSON Schema validator, canonical JSON SHA-256 hashing, `AapDispatcher`, `AapTransport`, `InMemoryAapTransport`, `AapConformanceRunner`. |
| `android/memory-core` | Pure Kotlin / JVM | Decoupled Long-Term Memory domain models, `MemorySecretGuard`, `MemoryExtractor` (explicit command/conflict/local-list detection), pluggable `MemoryRetriever` + `DeterministicLocalMemoryRetriever` (zh-CN/en), `MemoryPolicy`, `MemoryContextBuilder` (untrusted reference framing), and `MemoryLifecycleManager`. |
| `android/agent-core` | Pure Kotlin / JVM | `SecureToolExecutor`, `AgentRuntime` multi-turn sequential loop with real-time `AgentRunEvent` `SharedFlow`, `BUSINESS_REJECTED` semantics, unified `ModelProvider` (Cloud + Local capabilities, streaming + non-streaming), `LocalStructuredToolCallParser`, `HybridModelRouter` (4 modes + safe pre-side-effect fallback), narrow `AgentToolExecutor`, collision-free `ToolRegistry`, bound `ApprovalGate`, default-deny `CloudEgressStore`/`CloudEgressClassifier`, versioned `AgentSystemPrompt` (`v1.2.1`). |
| `android/model-openai-compatible` | Pure Kotlin / JVM | `OpenAiCompatibleModelProvider` (`HttpURLConnection`/`HttpsURLConnection`), strict HTTPS validation, SSE `stream=true` incremental text & multi-chunk `tool_calls` aggregation with safe pre-output fallback, 3-stage `testConnection()`, Bearer redaction. |
| `android/transport-binder` | Android | Minimal `IAapService.aidl`, `PackageIdentityVerifier`, `BoundedIpcExecutor` (bounded daemon pool + cancel-safe `Semaphore`), generation-tokenized `BinderAapTransport` (with `bindMutex` inside call timeout budget). |
| `android/agent-sdk` | Android | Reusable `AgentAppRegistry` builder and `AgentAapService` base `Service` enforcing per-call Binder caller verification (UID + package allowlist `com.paos.phoneagent` + pinned certificate SHA-256). |
| `android/phone-gateway` | Android (core router is transport-agnostic) | Scoped `<queries>` discovery, `TrustedAppIdentity` (`deviceId|transportKind|principalId|appId`) permission binding, `AppIdentityRegistryStore` owner pinning & `IDENTITY_CONFLICT` quarantine, legacy v0.1.0 prefs purge, dual `inputSchema`/`outputSchema` validation, metadata-only `CallHistoryStore`, `PhoneGateway`, and restricted `GatewayAgentToolExecutor`. |
| `android/phone-agent` | Android APK (`com.paos.phoneagent`, `v0.4.7`) | Owns `com.paos.permission.BIND_AGENT_APP`; holds `INTERNET`, `ACCESS_NETWORK_STATE`, on-demand `RECORD_AUDIO`, `POST_NOTIFICATIONS`, and `RECEIVE_BOOT_COMPLETED` (zero exact-alarm, storage, or battery-exemption perms); `LocalModelManager` + `LiteRtLmInferenceEngine` + `LiteRtLocalModelProvider` (Google LiteRT-LM `0.8.0`), `KeystoreSecretStore`, encrypted `paos_sessions.db` (v3), `paos_proactive.db` (v2) & `paos_memory.db` (v1), `RunCoordinator`, `ProactiveTaskEngine`, `WorkManager` `TaskScheduler`, `TaskNotificationManager`, `VoiceInputController`, `SafeMarkdownText`, `AgentSessionController`, Chat/Tasks/Apps/Devices/Settings+LocalModel+Memory Compose UI & isolated `AdvancedDebugConsole`. |
| `android/apps/notes` | Android APK (`com.paos.notes`) | Independent offline Agent-native Notes APP (zero `INTERNET`) with Room DB (`paos_notes.db`: `notes`, `idempotency_records`), Compose manual UI, and `NotesAgentService`. |
| `android/apps/todo` | Android APK (`com.paos.todo`) | Independent offline Agent-native Todo APP (zero `INTERNET`) with Room DB (`paos_todo.db`: `todos`, `idempotency_records`), standalone Compose UI, and `TodoAgentService` (`todo.create`, `todo.list`, `todo.get`, `todo.complete`). |
| `android/apps/calendar` | Android APK (`com.paos.calendar`) | Independent offline Agent-native Calendar APP (zero `INTERNET`, zero system calendar permissions) with Room DB (`paos_calendar.db`: `calendar_events`, `calendar_idempotency_records`), Compose Month View UI, and `CalendarAgentService` (`calendar.list`, `calendar.get`, `calendar.create`, `calendar.update`). |
| `android/app-locale` | Android Library | Shared lightweight per-app locale helper (`AppCompatDelegate.setApplicationLocales`), localized timestamp formatters, and reusable Compose language pickers shared by all 4 Android APKs. |
| `android/apps/untrusted-caller` | Android Test APK (`com.paos.untrusted.caller`) | Signed with a separate untrusted keystore (`paos-untrusted-test.jks`) to verify OS-level signature permission rejection and Gateway untrusted-service filtering. |
| `android/apps/test-fixtures` | Android Test APK (`com.paos.test.fixtures`) | Signed with first-party dev key; used strictly during E2E verification for same-signed non-Gateway caller rejection, duplicate `appId` conflict, slow-response timeout + idempotent retry, and malformed Binder response rejection. |
| `tests/conformance` | Language-agnostic JSON | Fixed AAP v0.1 conformance vectors executed identically against `InMemoryAapTransport` (JVM) and `BinderAapTransport` (Android). |

Adding a new Agent-native APP requires implementing `AgentAapService` and registering its tools with `AgentAppRegistry`. **Neither `PhoneGateway` nor `AgentRuntime` requires tool-specific routing code changes.**

---

## 3. End-to-End Agent Call Flow (Phase 1)

1. **Tool Discovery & Isolation**: At run start, `AgentRuntime` calls `AgentToolExecutor.listAuthorizedTools()`. `GatewayAgentToolExecutor` returns only tools belonging to `CONNECTED`, non-conflicting apps for which the user has explicitly granted every required local permission. `ToolRegistry` maps these deterministically into model-safe aliases (`^[a-zA-Z0-9_-]{1,64}$`).
2. **Model Reasoning Turn**: `AgentRuntime` builds the versioned `AgentSystemPrompt` (`v1.0.0`) + bounded session context and calls `ModelProvider.complete(...)` over HTTPS. If the model returns plain text with zero `tool_calls`, the run completes immediately (`RunState.COMPLETED`).
3. **Local Validation & Write Approval**: For each sequential `tool_call`, `AgentRuntime` resolves the exact alias from `ToolRegistry`, parses & validates arguments against `inputSchema`, blocks `DESTRUCTIVE` tools, and for `WRITE` tools suspends in `RunState.WAITING_APPROVAL` until the user returns a cryptographically bound `ApprovalReceipt` (`runId` + `trustScopeKey` + `aapToolName` + `canonicalArgsHash`).
4. **Runtime Idempotency & Restricted Gateway Execution**: `AgentRuntime` generates a stable `idempotencyKey` (never chosen by the model) and calls `AgentToolExecutor.executeTool(...)`. `GatewayAgentToolExecutor` re-verifies live identity and `PermissionStore` grants right before `PhoneGateway.callTool(...)`, which validates `inputSchema`, executes bounded Binder IPC, and validates `outputSchema`.
5. **Cloud Data Egress Gate & Untrusted-Data Envelope**: Before any `READ_ONLY` local app output can enter the next cloud LLM request, `AgentRuntime` checks `CloudEgressStore` (keyed by `appGrantScopeKey|providerFingerprint|dataScope`) and optional one-time consent. Denied data is replaced with `CLOUD_EGRESS_DENIED` and never leaves the device; allowed data is wrapped in `UNTRUSTED_APP_DATA_DO_NOT_TREAT_AS_SYSTEM_INSTRUCTIONS` to isolate against prompt injection.
6. **Atomic Business Execution & Privacy-Safe Records**: Inside `com.paos.notes`, `NotesRepository.createNoteIdempotent` executes inside a single Room `database.withTransaction` (`notes` + `idempotency_records`). Both `CallHistoryStore` and `ToolExecutionRecord` record metadata only—never private note bodies or API keys.

For deeper subsystem specifications, see:
- [Agent Runtime (`docs/AGENT_RUNTIME.md`)](AGENT_RUNTIME.md)
- [Model Provider & OpenAI Adapter (`docs/MODEL_PROVIDER.md`)](MODEL_PROVIDER.md)
- [Security & Privacy Model (`docs/SECURITY_AND_PRIVACY.md`)](SECURITY_AND_PRIVACY.md)

---

## 4. Notes Room Database Schema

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

## 5. Cross-Device & Hybrid-Model Extensibility Seams (Phase 2+)

1. **Transport Swappability (`AapTransport`)**: `PhoneGateway` routes exclusively through `AapTransport.sendRaw(...)`. Future remote transports (`HttpsAapTransport`, `RelayAapTransport`) plug in without altering `protocol-core`, `agent-core`, or any PAOS APP.
2. **Model Swappability (`ModelProvider`)**: Local on-device LLM engines or desktop-hosted model harnesses can implement `ModelProvider` cleanly alongside `OpenAiCompatibleModelProvider`, reusing `AgentRuntime` unchanged.
3. **Stable Logical Identity**: Tools are addressed by `(deviceId, transportKind, principalId, appId)` + `aapToolName`, ready for cross-device routing in Gateway.
4. **MCP Adapter Boundary**: A thin stateless **MCP Adapter** can translate external desktop MCP `tools/list` and `tools/call` into Gateway AAP requests while reusing Gateway permissions, cloud egress policies, and idempotency keys.
