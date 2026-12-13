# PAOS Security & Privacy Model

Phase 1 (`v0.2.0`) introduces cloud LLM reasoning to `com.paos.phoneagent` while strictly preserving all Phase 0 & Phase 0.1 cross-APP isolation boundaries and keeping `com.paos.notes` completely offline.

---

## 1. End-to-End Trust Boundaries

```text
[User]
  │  (Chat input, explicit Write Approval, Local Perm toggles, Cloud Egress toggles, API Key entry)
  ▼
[Phone Agent UI & AgentSessionController]
  │
  ├──► [ModelConfigStore + KeystoreSecretStore] ──► AndroidKeyStore (AES-256-GCM, URL-bound API key)
  │
  ├──► [AgentRuntime (pure JVM)] ──► [OpenAiCompatibleModelProvider] ══(HTTPS / TLS)══► [Cloud LLM]
  │         │  (holds ONLY AgentToolExecutor; ZERO access to Gateway/PermissionStore/IdentityRegistry)
  │         ├── ToolRegistry (immutable alias map, strict inputSchema validation)
  │         ├── ApprovalGate (runId + trustScopeKey + toolName + canonicalArgsHash binding)
  │         └── CloudEgressStore / CloudEgressPrompt (default-DENY before cloud upload)
  │         │
  │         ▼
  └──► [GatewayAgentToolExecutor] ──► [PhoneGateway]
                                          │  (re-verifies CONNECTED + zero IDENTITY_CONFLICT + live PermissionStore
                                          │   + validates inputSchema & outputSchema + error-code consistency)
                                          ▼  Binder IPC (signature perm + UID + package + cert SHA-256)
                                      [PAOS Notes (com.paos.notes — ZERO INTERNET permission)]
```

---

## 2. Execution vs. Management Isolation

- `AgentRuntime` receives **only** the narrow `AgentToolExecutor` interface (`listAuthorizedTools()` and `executeTool(...)`), implemented by `GatewayAgentToolExecutor`.
- `AgentRuntime` cannot enumerate unauthorized apps, cannot grant/revoke permissions, cannot modify `AppIdentityRegistryStore`, cannot alter `ModelConfigStore` or read API keys, and cannot invoke the manual debug console.
- The manual tool invocation console (`AdvancedDebugConsole.kt`) is isolated behind **Settings -> Advanced Debug Console** and is completely unreachable by the model.
- Legacy v0.1.0 SharedPreferences files (`paos_gateway_permissions`, `paos_gateway_history`) are proactively purged on `SharedPrefsPermissionStore` initialization so historical grants without `TrustedAppIdentity` binding can never survive upgrades.

---

## 3. Two-Layer Permission Model: Local APP Access vs. Cloud Data Egress

Phase 1 enforces **strict separation** between local on-device permission and cloud upload permission:

| Layer | Store & Key | Default | What It Controls |
|---|---|---|---|
| **Layer 1: Local APP Permission** | `SharedPrefsPermissionStore` keyed by `TrustedAppIdentity.grantScopeKey` (`deviceId\|transportKind\|principalId\|appId`) + `permission` (`notes.read`, `notes.write`) | **DENY** | Whether Phone Agent may call a tool on the local Android APP over Binder. |
| **Layer 2: Cloud Data Egress Policy** | `SharedPrefsCloudEgressStore` keyed by `appGrantScopeKey\|providerFingerprint\|dataScope` (`cloud.egress.summary` / `cloud.egress.content`) | **DENY** | Whether data returned by a local `READ_ONLY` tool may be included in an outgoing HTTPS request to a specific cloud `(baseUrl, modelId)`. |

### Privacy Guarantees (`v0.2.1` Unified `DataClassification` Policy)
- Granting `notes.read` or approving a `WRITE` tool **never** implicitly permits uploading returned app data to a cloud LLM.
- Tools declare optional `outputDataClassification` (`public`, `metadata`, `private_content`, `sensitive`). Any tool omitting `outputDataClassification` (`null`) defaults strictly to `private_content` (no top-level field-name blacklist heuristics!).
- Classification is enforced uniformly on **both read AND write** tool outputs:
  - `public`: allowed without extra cloud egress grant.
  - `metadata`: requires `cloud.egress.summary` or one-time `ALLOW_ONCE`.
  - `private_content` (and undeclared `null`): requires `cloud.egress.content` or one-time `ALLOW_ONCE`.
  - `sensitive`: **automatic persistent upload is prohibited by default** (`SENSITIVE_ONE_TIME_ONLY`).
- Switching provider name, Base URL (preserving path case), or `modelId` changes `providerFingerprint`, immediately isolates the session, cancels any active run, and invalidates prior cloud egress grants so zero historical private summaries can enter HTTP requests to the new provider.
- Revoking cloud egress immediately cancels any active run, scrubs affected local model history, and is re-checked right before **every** outgoing `ModelProvider.complete(...)` request (`CLOUD_EGRESS_REVOKED`). One-time `ALLOW_ONCE` consent is strictly scoped to that single run and never reused across subsequent runs.
- If cloud egress is denied, raw output is stripped **before** entering `workingMessages` and **never** leaves the device over HTTP (verified in both JVM Mock HTTP and Android E2E Mock HTTP tests inspecting full HTTP bodies).
- **Important**: Revoking cloud authorization prevents future uploads and clears affected local model context, but cannot recall data already transmitted to the cloud provider.

---

## 4. Write Operation Confirmation Binding

Every `SideEffect.WRITE` tool call requested by the model requires explicit human confirmation in `ApprovalGate`:
- The UI displays the exact target APP (`appName`, `appId`), `aapToolName`, `sideEffect`, formatted JSON `arguments`, and impact summary.
- Confirmation produces an `ApprovalReceipt` bound to:
  1. `approvedRunId`
  2. `approvedTrustScopeKey` (`deviceId|transportKind|principalId|appId`)
  3. `approvedToolName`
  4. `approvedCanonicalArgsHash` (`SHA-256` of canonicalized JSON arguments)
- `AgentRuntime` rejects execution (`APPROVAL_BINDING_MISMATCH`) if any field differs—preventing cross-run, cross-app, cross-tool, or argument-tampering replay.
- `SideEffect.DESTRUCTIVE` tools are unconditionally blocked locally (`allowDestructiveTools = false`).

---

## 5. API Key Protection & Network Permissions

- **Android Manifest Least Privilege** (verified via `aapt2 dump permissions`):
  - `com.paos.phoneagent`: `com.paos.permission.BIND_AGENT_APP` (`signature`) + `android.permission.INTERNET` (solely for user-configured HTTPS cloud model calls). Zero `QUERY_ALL_PACKAGES`, Accessibility, or Root.
  - `com.paos.notes` & `com.paos.todo`: **Zero `INTERNET` permission**, zero dangerous/special permissions. Both business APPs remain strictly offline with independent private Room databases (`paos_notes.db` and `paos_todo.db`) and completely isolated per-APP local permissions & cloud egress grants.
- **Durable Write-Safety & Restart Lock (`v0.3.0`)**:
  - `PendingWriteJournal` durably persists metadata-only summaries (never plaintext private arguments) via synchronous `SharedPreferences.commit()` before Binder IPC; save failure aborts write dispatch (`JOURNAL_PERSIST_FAILED`).
  - Any unresolved journal record blocks ALL new writes across process restarts (`am force-stop`), `startNewChat()`, model switches, and the Advanced Debug Console until explicitly resolved by the user.
  - Post-dispatch Binder `DeadObjectException` / `RemoteException` on writes conservatively maps to `OUTCOME_UNKNOWN` rather than `DENIED_UNAVAILABLE`; live tool definitions (`sideEffect`, schemas, `outputDataClassification`, `idempotencyRequired`) are re-verified immediately prior to execution.
- **Encrypted Credential Storage**: API keys are encrypted via `AndroidKeyStore` (`AES/GCM/NoPadding`, 256-bit key, random 12-byte IV, 128-bit auth tag) in `KeystoreSecretStore` and stored alongside `api_key_bound_url`. Plaintext API keys are never written to `SharedPreferences`, Logcat, or Git.
- **URL/Provider Change Re-Confirmation**: Changing `baseUrl` or `providerName` in `ModelConfigStore` immediately clears the old stored API key and requires re-entering a key bound to the new endpoint.
- **Strict HTTPS**: `usesCleartextTraffic="false"` and `@xml/network_security_config` block cleartext HTTP in production. Debug builds allow loopback (`127.0.0.1` / `localhost`) strictly for local Mock HTTP automated tests.

---

## 6. Protocol, Binder & Prompt-Injection Hardening

- **Gateway Dual-Schema Validation**: `PhoneGateway.callTool(...)` validates outgoing arguments against the pinned tool's `inputSchema` and validates incoming `result.output` against `outputSchema` before returning to the caller.
- **Error Code / Error Type Consistency**: `AapCodec.parseResponse(...)` rejects malformed provider responses whose JSON-RPC `error.code` contradicts `error.data.errorType` (e.g., `-32001` paired with `INVALID_ARGUMENTS`).
- **Bounded IPC Cancellation & Timeout**: `BoundedIpcExecutor` distinguishes caller `CancellationException` from `TimeoutCancellationException`, uses an `AtomicBoolean` single-release guard on `Semaphore` permits to eliminate acquire/cancel leaks, and includes `BinderAapTransport`'s `bindMutex` acquisition inside the call timeout budget.
- **Prompt Injection Defense-in-Depth**:
  1. System prompt Rule 7 explicitly labels all tool outputs as untrusted data.
  2. Allowed tool outputs are wrapped in `UNTRUSTED_APP_DATA_DO_NOT_TREAT_AS_SYSTEM_INSTRUCTIONS`.
  3. Local code enforces tool allowlists, schema validation, write-approval binding, and cloud egress—so injected text inside a note can never silently invoke a write tool or exfiltrate unauthorized data.
- **Privacy-Safe Logs & History**: `ToolExecutionRecord` and `CallHistoryEntry` record only metadata (`toolName`, `argumentKeys`, `status`, `durationMs`, `outcomeUncertain`, `cloudEgressBlocked`, `timestampIso`), never private note bodies or API keys. Verified automatically by scanning Logcat at the end of `./scripts/e2e-verify.sh`.

---

## 7. Phase 3 (`v0.4.0`) Unified Execution, Privacy Unification & Cross-Device Security

- **Unified `SecureToolExecutor` (No Bypass Paths)**: Phone Agent local LLM calls, Manual Debug Console invocations, paired Mac remote requests, and Safe Retries all execute through a single `SecureToolExecutor` instance enforcing cross-caller write serialization, shared `PendingWriteJournal` locks, live tool definition consistency checks (before and after approval), bounded approval timeouts, operation-ID-owned journal clearing, and `SafeErrorSanitizer` credential redaction.
- **Unified Notes/Todo Privacy Classification**: Any tool returning user free-text (`title`, `description`, `content`) declares `DataClassification.PRIVATE_CONTENT` (including `notes.list`, `notes.create`, `notes.get`, `todo.list`, `todo.get`, `desktop.demo.list`, and `desktop.demo.get`). Only minimal non-free-text receipts (`todo.create`, `todo.complete`, `desktop.status`) use `DataClassification.METADATA`. `APP_SUMMARY` grants never auto-upgrade to `PRIVATE_CONTENT`.
- **Mutual TLS Pinning & Three-Layer Cross-Device Authorization**:
  - Strictly TLSv1.3 / TLSv1.2 mTLS with explicit SHA-256 + DER certificate pinning (`MutualTlsConfig`); zero plaintext HTTP, zero trust-all mode, zero global `HostnameVerifier` override.
  - Android device EC P-256 private keys are hardware-bound in `AndroidKeyStore`; Mac PKCS#12 keystores use random 256-bit passphrases with `0600` POSIX permissions under `$PAOS_ENV_ROOT/desktop/identity/`.
  - Layer 1 (Device Pairing), Layer 2 (Per-Device App/Tool Grants), and Layer 3 (Cross-Device & Cloud Data Egress) are strictly separated. Remote writes ALWAYS require on-phone user approval; `SENSITIVE` data is never persistently auto-exported; cross-device idempotency keys are server-namespaced by authenticated peer `deviceId`.
  - Revoking cross-device or cloud authorization blocks future calls immediately (`Connection: close` + live trust-store check) and cancels pending undispatched remote approvals inside `SecureToolExecutor`, but cannot recall data already transmitted to another device or cloud provider. See [`docs/DEVICE_PAIRING.md`](DEVICE_PAIRING.md), [`docs/DEVICE_PROTOCOL.md`](DEVICE_PROTOCOL.md), and [`docs/PHASE3_1_REPORT.md`](PHASE3_1_REPORT.md).

## 8. Phase 3.1 (`v0.4.1`) Remote Security Closure Hardening

- **Five-Stage Live Remote Authorization**: `SecureToolExecutor` re-verifies live peer pairing, full 64-hex cert SHA-256, target app scope, live `toolDefinitionHash`, and Layer 2 tool permissions at `PRE_APPROVAL`, `POST_APPROVAL`, `PRE_DISPATCH`, `PRE_RETRY`, and `PRE_EGRESS`.
- **Zero Late Dispatch on Revoke / Disconnect / Stop**: Device unpair, tool revocation, client TCP EOF/disconnect, approval expiry, and foreground service stop immediately cancel matching undispatched remote waits with zero side effects and without disturbing local tools.
- **Execution vs. Return-Egress Separation**: Committed writes whose return payload is denied cross-device egress return `executionSucceeded = true`, `egressStatus = DENIED`, and `output = null` (surfaced cleanly in Mac CLI and `AgentRuntime` as `SUCCESS_EGRESS_DENIED` to prevent duplicate writes).
- **Atomic Cross-Process Trust Storage & Privacy-Safe Replay Ledger**: `AtomicLockedFile` + memory-only `DeviceConnectionTelemetry` eliminate Mac CLI vs. Desktop Gateway file races; collision-free 192-bit SHA-256 `r2-<48 hex>` keys + privacy-safe `RemoteOperationLedger` + `IdempotencyRecordPresence` checks prevent truncation collisions and unsafe automatic replay after restart, tool drift, or app-data clear.
- **Explicit Foreground Network Service & Bounded Discovery**: `PhoneNetworkForegroundService` (`START_NOT_STICKY`, `dataSync`, `exported="false"`) manages Phone LAN mTLS lifecycle; concurrent peer discovery is bounded (`2.5 s` total budget) so offline peers never stall local tools.

## 9. Phase 3.4 (`v0.4.4`) Business Rejection, Encrypted Local History & Voice Privacy

- **Generic Business Rejection (`BUSINESS_REJECTED`, `-32009`)**:
  - Business rejections (e.g., Calendar time conflicts or stale `expectedRevision`) never record `CONFIRMED_SUCCESS`, clear `PendingWriteJournal` and pre-dispatch `APPROVED_IN_FLIGHT` ledger entries, and remain clearly distinguished from `SUCCESS_EGRESS_DENIED` even when the user denies cloud upload of structured conflict metadata.
  - Structured conflict details (`METADATA` classification) still pass through the existing `CloudEgressPolicy` gate and never leak private titles/descriptions or bypass cloud upload authorization.
- **Encrypted Local Session History (`paos_sessions.db`)**:
  - Conversation titles and message bodies are encrypted at rest with `AndroidKeyStore` AES-256-GCM (`AndroidKeystoreChatCipher`, AAD-bound `enc:v1:...`); tool summaries persist metadata only; zero API keys or plaintext chat bodies appear in SQLite.
  - **Display vs. Model Context Isolation**: Historical sessions open strictly **read-only** and are never silently re-injected into `AgentRuntime` or uploaded to a cloud model.
  - Deleting one or all conversations never clears `PendingWriteJournal`, permissions, or device trust records.
- **Safe Static Markdown (`SafeMarkdownText`)**: Pure Jetpack Compose text rendering with zero `WebView`, HTML evaluation, JavaScript execution, or remote resource fetching.
- **Voice Input Privacy (`VoiceInputController`)**:
  - Requests `RECORD_AUDIO` only on explicit microphone tap; prefers on-device `SpeechRecognizer` (`API 31+`) and requires an explicit **Online Speech Consent** confirmation before invoking network-based speech recognition.
  - Populates the composer input box only (never auto-sends or auto-approves tools), writes zero audio files to disk, and performs zero background listening or wake-word monitoring.
- **Carry-Forward Phase 3.1 Audit P1 Gates**: Three Phase 3.1 audit items remain explicitly open as Phase 4 remote Harness entry gates (not closed by Phase 3.4 or Phase 3.5):
  1. Legacy grants may bypass full identity binding (旧版授权可能绕过完整身份绑定).
  2. Unsafe replay after clearing target APP data within the same Gateway session (Gateway 同一会话中清除目标 APP 数据后的不安全重放).
  3. Certain remote failure responses may be erroneously mapped to success (部分远程失败响应可能被错误映射为成功).

## 10. Phase 3.5 (`v0.4.5`) Strict Tool-Call Guards, History Provenance & Proactive Task Security

- **Strict Model Tool-Call Completion Validation**: Both streaming SSE and non-streaming completion paths (`OpenAiCompatibleModelProvider`) plus `AgentRuntime` refuse to dispatch tool calls under `length`, `content_filter`, `stop`, `null`, unknown, or contradictory `finish_reason`, reject missing/blank/non-object `arguments` (never auto-filling `{}`), and reject invalid/negative `index`, duplicate/conflicting `id`, or late `function.name` deltas.
- **History Provenance & Cloud-Egress Revocation Cleanup (`paos_sessions.db` v2)**: Persisted assistant replies track `providerFingerprint`, `egressGrantKeysCsv`, `usedOneTimeEgress`, and `provenanceVersion`. Revoking cloud egress immediately cancels active runs, scrubs in-memory context, redacts affected derived replies (and conservatively redacts legacy `provenanceVersion = 0` rows) without deleting unrelated conversations or business app records, and blocks late writes via `revocationEpoch` and `deleted_conversations` tombstones.
- **Voice Lifecycle & Generation Hardening**: `MainActivity` cancels voice recognition on `ON_PAUSE`/`ON_STOP`, `AndroidSpeechRecognitionEngine` never silently falls back from on-device to online recognition, and `VoiceInputController` invalidates stale callbacks via `AtomicLong` session generations.
- **Proactive Task Least Privilege & Independent Authorization**:
  - Background tasks NEVER inherit foreground chat permissions or cloud egress grants; each task requires explicit revision-bound authorization (`ScheduledTaskPolicy`) pinned to full `TrustedAppIdentity`, live `toolDefinitionHash`, and `providerFingerprint`.
  - Code-enforced `AgentRunExecutionPolicy` blocks ALL `WRITE`, `DESTRUCTIVE`, remote device, and out-of-scope tools and disables interactive popups; `SENSITIVE` data is permanently prohibited from background cloud egress.
  - WorkManager `Data` holds only non-sensitive IDs; task titles, instructions, and summaries are encrypted in `paos_proactive.db` with `AndroidKeyStore` AES-256-GCM; notifications (`VISIBILITY_PRIVATE`) show only the task title and generic completion status; Phone Agent requests zero exact-alarm and zero ignore-battery-optimization permissions.

## 11. Phase 3.6 (`v0.4.6`) Long-Term Memory Security, Revocation & Pre-Fix Hardening

- **Zero Partial Streaming Residue on Revocation**: Cloud-egress or memory revocation clears `streamTextBuffer`, immediately redacts in-flight `STREAMING` assistant placeholders (`""` + `REDACTED` + `redactedByRevocation = 1`), and blocks late unredacted overwrites transactionally.
- **Dedicated Encrypted Memory Storage (`paos_memory.db`)**: `subject`, `content`, `tags`, and `sourceReference` are encrypted via `AndroidKeyStore` AES-256-GCM (`paos_memory_aes_gcm_v1`) with per-field AADs (`mem:<id>:subject|content|tags|source`) and zero plaintext disk index; decryption failures throw explicit errors without plaintext fallback.
- **Secret Exclusion & Prompt-Injection Isolation**: `MemorySecretGuard` rejects API keys, tokens, JWTs, private keys, passwords, OTPs, and financial card numbers. Authorized memories enter model prompts strictly wrapped in `[UNTRUSTED_USER_MEMORY_REFERENCE_ONLY]` and cannot grant app permissions, bypass `SecureToolExecutor` write approval, or override background `readOnlyOnly = true`.
- **Independent Memory Authorization & Provenance Cascade**: Foreground cloud memory grants (`memoryId + memoryRevision + providerFingerprint`) and background task memory grants (`taskId + taskRevision + memoryId + memoryRevision + providerFingerprint`) are default DENY and never inherited across foreground/background or across model providers. Updating a memory increments `revision` and revokes old-revision grants; deleting/disabling/revoking cancels affected runs, scrubs `sessionHistory`, redacts derived chat messages (`paos_sessions.db` v3) and proactive summaries (`paos_proactive.db` v2), and blocks late writes via `deleted_memories` tombstones.
- **Carry-Forward Phase 3.1 Audit P1 Gates**: The three Phase 3.1 remote execution P1 items listed in Section 9 remain OPEN prior to Phase 4 Harness integration. See [`docs/MEMORY_POLICY.md`](MEMORY_POLICY.md) and [`docs/PHASE3_6_REPORT.md`](PHASE3_6_REPORT.md).

## 12. Phase 3.7 (`v0.4.7`) On-Device LLM & Hybrid Routing Security Boundaries

- **Strict Offline Isolation in `LOCAL` Mode**: When `ModelRoutingMode.LOCAL` is selected, `HybridModelRouter`, `AgentSessionController`, and `ProactiveTaskEngine` enforce ZERO external cloud API requests — never silently falling back to Cloud when the local model is missing, fails, hits context/capability limits, or runs in background workers (`STRICT_LOCAL_BACKGROUND_DEFERRED`). Verified via a real loopback HTTP trap server (`cloudHits == 0`) across chat, summarize, translate, memory query, read-only Binder tool calls, and proactive tasks.
- **No Security Bypass for On-Device Tool Calls**: On-device LLM tool calls (`LocalStructuredToolCallParser`) are restricted to `READ_ONLY` (`supportsWriteTools = false`), strictly validated against `ToolRegistry` and `JsonSchemaValidator`, and executed exclusively through `AgentRuntime` -> `SecureToolExecutor` -> `PhoneGateway` -> Binder IPC. Revoked app permissions immediately block on-device tool execution; arbitrary model text is never executed as commands.
- **Safe Post-Failure Cloud Fallback (Anti-Duplicate-Write Gate)**: `HybridModelRouter.evaluateFallbackAfterLocalFailure(...)` unconditionally forbids automatic fallback to Cloud whenever `hadSideEffects == true`, `hasUncertainWrite == true`, `producedVisibleOutput == true`, `mode == LOCAL`, or `mode == LOCAL_FIRST && !allowCloudFallbackInLocalFirst`. When pre-side-effect fallback to Cloud IS authorized, `AgentSessionController` resets local-only context and re-runs full Cloud Memory & Cloud Data Egress authorization before transmitting anything off-device.
- **Model File & Resource Safety**: Imported `.litertlm` / `.task` files live strictly in app-private `filesDir/local_models/` (zero broad external storage permissions, zero weights bundled in APK), undergo extension, disk-space, minimum-size, magic-header (`LITERTLM` / `PK`), and SHA-256 validation, are never treated as trusted executable code, run under single-queue serialization with timeouts and output caps, and unload automatically on critical Android memory pressure (`onTrimMemory`).
- **Carry-Forward Phase 3.1 Audit P1 Gates**: The three Phase 3.1 remote execution P1 items listed in Section 9 remain OPEN prior to Phase 4 Harness integration. See [`docs/ON_DEVICE_LLM.md`](ON_DEVICE_LLM.md), [`docs/HYBRID_ROUTER.md`](HYBRID_ROUTER.md), and [`docs/PHASE3_7_REPORT.md`](PHASE3_7_REPORT.md).

## 13. Phase 3.7.1 (`v0.4.7.1`) Hybrid Authorization Hardening, Live Revocation & File Integrity

- **Unified Cloud Egress Policy Across All Entry Points (P1-01)**: `DefaultModelRoutingPolicy` + `PolicyEnforcingCloudModelProvider` + `OpenAiCompatibleModelProvider.preRequestAuthorizationGate` enforce consistent `CLOUD` / `LOCAL` / `AUTO` / `LOCAL_FIRST` rules across foreground chat, local->cloud fallback, background proactive AI tasks (`LOCAL_FIRST_BACKGROUND_CLOUD_NOT_AUTHORIZED` when fallback is disabled), and Settings Cloud Connection Tests (`testConnection()` cannot bypass `LOCAL` or unauthorized `LOCAL_FIRST`).
- **Live Authorization Revision & Mid-Run Revocation (P1-02)**: Any mutation to routing mode, `allowCloudFallbackInLocalFirst`, `privacyRequiresLocalOnly`, or `cloudProviderFingerprint` atomically bumps `ModelAuthorizationSnapshot.revision` under a synchronized lock. Live re-checks run before every cloud request, after async memory/egress confirmation dialogs, before local->cloud fallback (re-reading live settings instead of stale start-of-run snapshots), and before every multi-turn `AgentRuntime` cloud turn. Revoking cloud authorization immediately disconnects active HTTP/SSE sockets via `cancelActiveRequest()`, blocks subsequent turns/tools, and never auto-resumes. Already-transmitted external API data cannot be recalled by the client.
- **Transactional Model Import & Integrity Distinction**: Model imports stage to unique `*.importing` temp files, preserve existing models via `.backup` rollback on any validation/IO/disk/commit/cancel failure, recover incomplete swaps on startup, and explicitly distinguish `FINGERPRINT_AND_HEADER_ONLY` from `EXPECTED_SHA256_MATCHED`.
- **Carry-Forward Phase 3.1 Audit P1 Gates**: The three Phase 3.1 remote execution P1 items listed in Section 9 remain OPEN prior to Phase 4 Harness integration; none are closed by Phase 3.7.1. See [`docs/PHASE3_7_1_REPORT.md`](PHASE3_7_1_REPORT.md).

## 14. Phase 3.7.2 (`v0.4.7.2`) Request-Level Permit Linearization, Immutable Task Ceilings, Credential Revision & Crash-Safe Model Storage

- **Linearized Request-Level Cloud Permits (P1-01)**: Every outbound cloud HTTP/SSE call (including `complete`, `completeStream`, non-streaming fallback, and Stage 1 & Stage 3 of `testConnection`) acquires a unique `CloudRequestPermit` (`REGISTERED -> IN_FLIGHT -> COMPLETED/CANCELLED`) bound to `requestId`, `taskRunId`, `origin`, `policyRevision`, `providerFingerprint`, and `credentialRevision`. The linearization point `permit.tryEnterNetworkSend()` executes under a fast in-memory lock immediately before `conn.outputStream` write (never holding the lock during blocking socket I/O), and revocations cancel registered/in-flight permits and disconnect sockets outside the lock with zero permit leaks. Data already transmitted on the wire before revocation cannot be recalled by the client.
- **Immutable Task Authorization Ceiling & Sticky Revocation (P1-02)**: Every foreground and background task captures a creation-time `TaskAuthorizationHandle`. Runtime policy changes can only restrict or permanently revoke an existing task — never retroactively granting cloud access to a task created under `LOCAL` or unauthorized `LOCAL_FIRST`, and never resurrecting a revoked task if cloud access is later re-enabled.
- **Independent Opaque `credentialRevision` (P2-1)**: `KeystoreSecretStore` maintains a persisted monotonic `credentialRevision` (never exposing key plaintext or reversible digests in task authorizations, logs, UI, or reports) incremented on every save, rotate, re-bind, or clear and synced into `DefaultModelRoutingPolicy`, immediately invalidating prior tasks and permits on API-key-only rotation (`CLOUD_CREDENTIAL_CHANGED`).
- **Immutable Versioned Model Files & Authoritative SHA-256 Crash Recovery (P2-2)**: `LocalModelManager` stages imports to `staging_<nonce>.importing`, moves validated files to unique immutable paths (`<base>_<shaPrefix>_<nonce>.<ext>`), commits metadata synchronously via `SharedPreferences.commit()`, and deletes obsolete files only after commit succeeds. Startup recovery treats committed metadata as authoritative, handles legacy `v0.4.7.1` `.backup` swaps via full SHA-256 verification (closing the same-size/different-SHA-256 crash window), and marks unprovable consistency as `LocalModelState.FAILED` without loading unverified files.
- **Phase 3.8 (`v0.4.8`) Security Closure**:
  - **Atomic Credential Snapshot**: `KeystoreSecretStore.readCredentialSnapshotForRevision(...)` binds `(apiKey, boundBaseUrl, credentialRevision)` under one lock and integrates with `DefaultModelRoutingPolicy`'s live credential revision provider, eliminating the window between key rotation and policy update; persistence failure fails closed and cancels active permits.
  - **Phase 3.1 Remote P1 Problem A (CLOSED)**: Legacy string-key remote grants lacking full v2 identity binding (`peerDeviceId`, full 64-hex `peerCertSha256`, `targetDeviceId`, `targetAppScopeKey`, `appId`, `toolName`/`classification`, `toolDefinitionHash`, `grantSchemaVersion >= 2`, `protocolVersion`) now fail closed by default and require explicit re-authorization; users can audit and purge invalidated legacy grants in the Unified Permission Center.
  - **Phase 3.1 Remote P1 Problem B (CLOSED)**: Each AAP APP automatically persists a private `instanceGeneration` UUID inside `AgentAapService`; `PhoneGateway.queryLiveAppInstanceGeneration(appId)` detects `pm clear` / reinstall even within the same Gateway session, and `SecureToolExecutor` refuses unsafe replay/retry with `APP_INSTANCE_CHANGED`.
  - **Phase 3.1 Remote P1 Problem C (CLOSED)**: `HttpsDeviceClient` and `CompositeDeviceToolExecutor` reject non-2xx `"result"` payloads, contradictory execution statuses (`FAILED`/`OUTCOME_UNKNOWN`), `executionSucceeded == false`, `outcomeUncertain == true`, and `ALLOWED && output == null`; uncertain writes never auto-retry.
  - **Unified Permission Center Isolation**: Aggregates viewing and real store-backed revocation across 6 independent domains (Model Routing Policy, APP Local Tools, APP Cloud Egress, Memory Cloud Grants, Proactive Tasks, Remote Devices) without ever merging separate permissions into a single switch.
  - **Upgrade & Onboarding Safety**: First-launch onboarding never expands default permissions and automatically skips when upgrading from earlier PAOS versions with existing user state. See [`docs/PHASE3_8_REPORT.md`](PHASE3_8_REPORT.md).

## 15. Phase 3.8.1 (`v0.4.8.1`) Final Mobile MVP Security Acceptance Closure

- **End-to-End APP `expectedAppInstanceGeneration` Binding (P1-01)**:
  - `expectedAppInstanceGeneration` propagates as top-level AAP `tools/call` metadata (outside business JSON Schemas) across `SecureToolExecutor` -> `AgentToolCallRequest` -> `GatewayAgentToolExecutor` -> `PhoneGateway` -> `AapClient` -> Binder IPC -> `AgentAapService` / `AapDispatcher` -> target APP execution check **strictly before** any business side effects.
  - `GatewayAgentToolExecutor.queryAppInstanceGeneration(...)` performs strictly live `app/describe` queries with **zero cached fallback**; `AgentAapService` fails closed (`null`) if `SharedPreferences.commit()` fails and supports optional `databaseInstanceEpoch()` binding.
  - Mismatched or unavailable live generations fail closed with `-32010` (`APP_INSTANCE_CHANGED`, `retryable = false`, zero side effects), closing the TOCTOU window between Gateway check and target APP execution (including mid-approval wipes and post-timeout wipes). Legacy APPs omitting `instanceGeneration` remain compatible for read-only calls and initial approved writes, while automatic write replay is conservatively blocked (`MANUAL_VERIFICATION_REQUIRED`).
- **Global Credential Persistence Failure Handling (P1-02)**:
  - `KeystoreSecretStore`, `ModelConfigStore`, `ModelRoutingPolicy`, and `OpenAiCompatibleModelProvider` coordinate an explicit `CredentialStoreState` (`READY` / `MUTATING` / `UNAVAILABLE` / `PERSISTENCE_UNCERTAIN`).
  - Even when Android `SharedPreferences.commit()` mutates in-memory state before returning `false`, `KeystoreSecretStore` unconditionally advances `cachedRevision`, transitions to `PERSISTENCE_UNCERTAIN`, persists an uncertainty marker, blocks all credential reads (`readCredentialSnapshot*`, `hasApiKeyBoundTo`), and triggers `DefaultModelRoutingPolicy.invalidateCredentialsForPersistenceFailure(...)` — cancelling all registered/in-flight `CloudRequestPermit`s AND globally invalidating unregistered pre-existing tasks without disrupting `LOCAL` mode or local rules. Clean recovery via explicit re-save or clear never resurrects previously invalidated tasks.
- **Historical Memory Privacy Closure (Section 6)**:
  - Multi-turn provenance tracking across foreground chat (`sessionHistory` + encrypted `paos_sessions.db` + `AgentRuntime.filterValidPriorMessages` + `priorMemoryTokenValidator`) guarantees local-only memories read on-device never leak when switching to Cloud, prior turns referencing revoked/disabled/edited memories are dropped before sending and abort active multi-turn cloud loops, and editing a memory while a cloud confirmation dialog is open blocks both `ALLOW_ONCE` and `ALLOW_PERSISTENT` (`expectedRevision` check in `MemoryLifecycleManager.grantForegroundCloudAccess`).
  - Deleting or disabling a memory immediately blocks retrieval and cloud egress of derived content while preserving the user's own historical chat prompts and business APP records. See [`docs/PHASE3_8_1_REPORT.md`](PHASE3_8_1_REPORT.md).

## 16. Phase 3.8.2 (`v0.4.8.2`) Execution Authority Lifecycle, Grant Provenance & Privacy Migration Closure

- **Durable Grant Provenance Ledger (`AutonomousGrantLedger`)**:
  - Tracks explicit provenance (`USER_GRANTED`, `AUTONOMOUS_GRANTED`, `LEGACY_UNVERIFIED`) in `paos_autonomous_grant_ledger_v1` using write-ahead synchronous `SharedPreferences.commit()` **before** mutating `PermissionStore`. If ledger commit fails, the operation fails closed without granting.
  - Strictly restricts Full Autonomous auto-grants to whitelisted local first-party PAOS APP IDs (`paos.notes`, `paos.todo`, `paos.calendar`). Third-party APPs and remote device APPs are never auto-granted.
  - Pre-existing user grants are preserved as `USER_GRANTED` and never misclassified or revoked when Full Autonomous Mode is disabled.
- **Active User Revocation Override Precedence**:
  - Any user-initiated revocation of a local APP permission, per-APP cloud egress grant, global **Revoke All Cloud Egress**, or memory cloud grant is durably recorded as a revocation override.
  - User revocation overrides strictly take precedence over Full Autonomous Mode on every subsequent chat run until the user explicitly re-grants that permission.
- **Crash-Safe Reclamation & Legacy Privacy Migration**:
  - Downgrading from Full Autonomous Mode immediately converges runtime authority, cancels any active foreground run, marks `pendingCleanup = true` durably, reclaims **only** `AUTONOMOUS_GRANTED` grants, and clears `pendingCleanup` only after full revocation and durable commit succeed. Any interrupted cleanup automatically resumes on next startup.
  - Upgrading from a pre-`v0.4.8.2` install that had legacy Full Autonomous persisted without a ledger marks pre-existing grants as `LEGACY_UNVERIFIED`, revokes them fail-closed, and displays a clear one-time upgrade notice requiring explicit re-confirmation.
- **Run-Scoped Cloud & Memory Egress Under Full Autonomous**:
  - Full Autonomous Mode uses run-scoped `ALLOW_ONCE` for non-sensitive `APP_SUMMARY` / `PRIVATE_CONTENT` and eligible non-revoked memories — **never** creating permanent `CloudEgressStore` or `MemoryCloudGrant` entries.
  - `SENSITIVE_ONE_TIME_ONLY` data always requires explicit single-use user confirmation even in Full Autonomous Mode; `MemorySecretGuard`, revision checks, provenance, and `livePolicyRecheck` remain unconditionally enforced.
- **Fail-Closed Authority Persistence & Process-Restart Reset (`ThemeSettingsStore`)**:
  - `setAuthorityLevel(...)` checks synchronous `SharedPreferences.commit()` return values: enabling Full Autonomous fails closed to `STANDARD` on commit failure; disabling Full Autonomous immediately converges runtime to `STANDARD` and never reverts to `FULL_AUTONOMOUS` on disk failure.
  - Across process restarts, a previously persisted `full_autonomous` setting always initializes runtime in `STANDARD`, reclaims any remaining `AUTONOMOUS_GRANTED` entries, and requires explicit in-process user reconfirmation before restoring Full Autonomous Mode.
- **Fail-Closed Structured JSON Model Mode Migration (`LocalModelSettingsStore`)**:
  - Replaced fragile string replacement with structured JSON AST parsing. Legacy `CLOUD` -> `CLOUD`, `LOCAL` -> `LOCAL`, `LOCAL_FIRST` -> `LOCAL`, `AUTO` -> `LOCAL` (with a one-time notice allowing active opt-in to Cloud), and any unknown mode, corrupted JSON, or migration commit failure fails closed to strict `LOCAL` (never silently expanding cloud access) while preserving all other runtime parameters.
- **Simple Mode Safety Visibility**:
  - Simple Mode hides non-essential technical diagnostics, never security risk notices: the Full Autonomous warning banner remains visibly displayed in Chat with one-tap access to Execution Authority settings, while Auto-Write displays a compact status indicator.
- **Scope Boundaries Preserved**:
  - Execution Authority applies exclusively to foreground `local:agent` calls. Paired remote device RPCs, Manual Debug Console calls, and `ProactiveTaskEngine` background tasks remain completely isolated under their own independent authorization, approval, and idempotency guarantees.

## 17. Phase 3.8.3 (`v0.4.8.3`): revocation and legacy recovery

This section supersedes §16's historical migration rule. The level selected at upgrade is **not** evidence of who granted access. Schema 1 could infer `USER_GRANTED` from raw storage, so its ambiguous grants also require fresh confirmation. A verified schema 2 grant is preserved only while its scope and underlying record agree.

- **Startup**: Deny access until all three stores have been enumerated. Persist the plan (`REVOKING`), remove unverifiable and old automatic grants, persist `VERIFYING`, enumerate again, then commit `COMPLETED`. Every launch reconciles actual storage, including partially completed and previously initialized installations. Verified legacy keys remain denial records, not usable grants. `BACKGROUND_TASK` rows are not foreground grants and are not removed by this migration.
- **User actions**: `PermissionCoordinator` serializes authority changes, user mutations, and automatic grants on the ledger mutex. A queued revoke immediately invalidates in-flight permission epochs. Before changing the underlying store, record the source or denial and a pending mutation. Require a successful store write, verification and final commit before reporting success. An explicit grant after a bulk revoke makes an exception only for that exact key.
- **Recovery**: Production uses a second private preferences file with a pending marker and SHA-256 digest of the committed ledger. This detects torn updates, invalid JSON, and missing or mismatched files; it is not an authentication mechanism against an attacker controlling app storage. Failed writes do not publish an uncommitted preferences map. When origin or denials cannot be reconstructed, recovery requires explicit grants even for absent keys. Unreadable stores or failed verification keep access closed.
- **Use**: Gateway discovery and dispatch intersect live grants with the ledger. Full Autonomous is limited to verified local first-party identities. Cloud calls require a current provider, APP scope, live identity, and either explicit persistent authority or permission scoped to that run. Memory is checked by ID, revision, provider, active status, classification and secret guard; historical derivatives require valid provenance. The HTTP writer checks again for streaming and non-streaming calls. A background task must still pass its own task/revision/scope checks; the foreground ledger cannot grant it access.
- **Limits**: No revocation can retract data already transmitted or undo an operation already accepted by another APP. The files are independent writes, not independent disks. If all durable media fail before any evidence changes, a later process cannot distinguish that failure from the prior unchanged installation. Runtime denial and warnings still apply; no cross-restart guarantee is made in this case.

## 18. Phase 3.9 & Phase 3.9.1 (`v0.4.9.1`): Autonomous Operation Ledger, Recovery Provenance & Fail-Closed Persistence

- **Write-Operation-Level Encrypted Ledger (`autonomous_operation_records`, Room v5 `MIGRATION_4_5`)**: Every write operation in an autonomous task is durably recorded (`PREPARED -> DISPATCHED -> CONFIRMED_SUCCESS / DEFINITELY_FAILED / OUTCOME_UNKNOWN`) in AES-256-GCM encrypted SQLite with AAD `"op:<taskId>:<logicalOperationId>"` (storing only canonical args SHA-256 hashes and minimal receipts — zero plaintext private arguments). `SecureToolExecutor` refuses to dispatch if ledger write fails (`OPERATION_LEDGER_WRITE_FAILED`) and persists `CONFIRMED_SUCCESS` **before** clearing `PendingWriteJournal`, closing the commit-then-crash duplicate-write window across `am force-stop` and replan `stepId` changes (`DUPLICATE_WRITE_PREVENTED`).
- **Fail-Closed Checkpoint Recovery (`CheckpointRecoveryValidator`)**: Resume always reloads the latest record by `taskId` from Room and checks `deleted_checkpoints` tombstones. It strictly blocks legacy `v1` checkpoints (`LEGACY_CHECKPOINT_UNSUPPORTED`), unresolved writes, `providerFingerprint` drift, rotated `credentialRevision`, expired one-time cloud egress or memory grants, revoked persistent egress or modified/deleted memory revisions, and missing/`null`/drifted APP `instanceGeneration` keyed by full `targetGrantScopeKey` — verified with `0` HTTP hits against real HTTP Trap Servers.
- **Untrusted Step Artifacts & Fail-Closed Checkpoint Persistence**: Inter-step and recovered dependency summaries are carried in structured `StepArtifact` records framed under `UNTRUSTED_STEP_ARTIFACT_DATA_NOT_INSTRUCTIONS` and filtered live against current cloud egress grants and one-time flags. Checkpoint persistence returns an explicit `Boolean`, never emitting `TaskCheckpointSaved` or surfacing an unpersisted checkpoint on disk failure. See [`docs/PHASE3_9_1_REPORT.md`](PHASE3_9_1_REPORT.md).

## 19. Phase 3.9.2 (`v0.4.9.2`): Fail-Closed Ledger Reads, Unified Evidence Privacy Projection & Honest Verification

- **Fail-Closed Operation Ledger Reads (`LedgerReadResult`)**: `AutonomousOperationLedger` and `SessionRepository` never convert SQLite query errors, AES-GCM decryption failures, or row/payload integrity mismatches into empty lists or `null`. Any ledger read failure returns `OPERATION_LEDGER_UNAVAILABLE`, blocks write dispatch and checkpoint recovery, never auto-clears the ledger, and preserves `PendingWriteJournal`. Terminal `CONFIRMED_SUCCESS` records cannot be downgraded or overwritten by subsequent failure/cancellation paths.
- **Unified Cloud-Facing Evidence Privacy Projection (`StepArtifactManager`)**: Strictly separates full local trusted execution evidence from cloud-facing evidence projections. `businessObjectId`, `businessRevision`, private content, conflict/error details, and derived summaries are projected into cloud prompts (planning, step execution, replanning, semantic goal verification, and recovery) **only** when their actual `DataClassification` and live `egressGrantKeys` are authorized for the active run and non-expired (`allowOneTimeArtifacts = false` on recovery). Write commits default to `cloudEgressApproved = (dataClassification == PUBLIC)` until `AgentRuntime` confirms egress authorization, closing the write-commit-before-egress crash window. Verified with `0` leaked privacy markers across raw loopback HTTP request bodies (`Phase392PrivacyHttpTrapTest`).
- **Legitimate Identical-Args Independent Writes vs. Illegal Retries**: Distinguishes stable `logicalOperationId` retries/replan/recovery duplicates (hard-blocked with `DUPLICATE_WRITE_PREVENTED`) from legitimate independent identical-args writes (same step, explicit multi-count planned steps, or explicit non-auto-approvable `isAdditionalDuplicateWarning` confirmation).
- **Accurate Goal Verification & Replan Integrity**: `GoalVerifier` enforces strict `CREATE`/`UPDATE`/`DELETE`/`READ` & `WRITE`/`DESTRUCTIVE` matching, target APP/tool matching, canonical deduplication by `logicalOperationId`/`idempotencyKey`, 1:1 exclusive evidence assignment across independent requirements, and unconditional Fast Path verification even without write permissions; `PlanValidator` blocks replans that drop unmet immutable mutating requirements (`PLAN_DROPPED_REQUIRED_ACTION`). See [`docs/PHASE3_9_2_REPORT.md`](PHASE3_9_2_REPORT.md).
