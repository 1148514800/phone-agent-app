# PAOS Hybrid Model Router (`docs/HYBRID_ROUTER.md`)

Phase 3.7 (`v0.4.7`), Phase 3.7.1 (`v0.4.7.1`), and Phase 3.7.2 (`v0.4.7.2`) establish a clean separation between:
- **`HybridModelRouter`** (`android/agent-core/.../HybridModelRouter.kt`): decides which execution target is best suited for the current task.
- **`ModelRoutingPolicy`** (`android/agent-core/.../ModelRoutingPolicy.kt`): enforces whether an execution target (especially any outbound Cloud LLM call) is **currently authorized**, mints immutable **`TaskAuthorizationHandle`** ceilings, coordinates linearized request-level **`CloudRequestPermit`** lifecycles, tracks both policy `revision` and opaque **`credentialRevision`**, and aborts in-flight cloud requests upon runtime revocation.

```text
User Request / Background Task / Connection Test
  ├──► HybridModelRouter (suitability) + ModelRoutingPolicy (authorization + live revision)
  ├──► Tier 1: Deterministic Local Rules (zero LLM, zero network)
  │            e.g., local memory listing, explicit memory capture, offline Rule proactive tasks
  ├──► Tier 2: On-Device LLM (LiteRT-LM / Qwen2.5-1.5B-Instruct, zero network)
  │            e.g., simple chat, summarize/translate, single-APP READ_ONLY tool queries
  └──► Tier 3: Guarded Cloud LLM (PolicyEnforcingCloudModelProvider -> OpenAI-compatible HTTPS/SSE)
               e.g., complex planning, multi-APP collaboration, WRITE tools (with ApprovalGate)
                      │
                      ▼
        Unified AgentRuntime -> SecureToolExecutor -> PhoneGateway -> Binder IPC
                             (Notes / Todo / Calendar)
```

---

## 1. User-Selectable Running Modes

| Mode | Default? | Behavior | Cloud Fallback Allowed? |
|---|---|---|---|
| **`CLOUD`** (`云端模式`) | **Yes** (preserves existing user behavior on upgrade) | Routes all non-rule requests to the user's configured Cloud `ModelProvider`. | N/A (cloud primary) |
| **`LOCAL`** (`本地模式`) | No | **Strictly offline.** Uses ONLY deterministic local rules and the on-device LLM. Requires no Cloud API Key and no internet. | **NEVER.** Even if the local model is missing, fails, or hits capability limits, `LOCAL` mode refuses to fall back to Cloud. |
| **`AUTO`** (`自动模式`) | No | Classifies task complexity locally (zero cloud calls for routing): simple chat, summarize/translate, and simple single-APP read queries run on-device when ready; complex planning, writes, multi-APP tasks, or oversized contexts route to Cloud when authorized & online. If Cloud is offline/unconfigured, falls back locally for tasks fitting local context. | Yes, before side effects & when privacy/cloud rules permit. |
| **`LOCAL_FIRST`** (`本地优先模式`) | No | Prefers deterministic rules and on-device LLM first. | **Only** when user explicitly enabled **"Allow Cloud Fallback in Local-First"** (`allowCloudFallbackInLocalFirst = true`), privacy allows cloud, network is online, and cloud is configured. Otherwise stays strictly local or blocks cleanly. |

---

## 2. Explainable Feature Extraction, Complexity Classification & Structured Audit (Phase 3.7.1)

`HybridModelRouter.extractFeatures(...)` and `classifyTaskComplexity(...)` extract structured signals (`referencedDomains`, `hasDestructiveOrDeleteIntent`, `hasMutatingWriteIntent`, `hasAnalyticalOrPlanningIntent`, `hasReadQueryIntent`, `hasTextTransformIntent`, `isEllipticalFollowUp`, `requiresWriteOrDestructiveCapability`, `exceedsLocalContextBudget`) combining current input, registered tool capabilities, and recent multi-turn context into 7 deterministic buckets:

- `SIMPLE_CHAT`
- `SUMMARIZE_OR_TRANSLATE`
- `SIMPLE_READ_TOOL` (e.g., single-APP read queries, including Chinese nouns such as `"查询我今天的日程安排"`)
- `MULTI_APP_READ` (e.g., `"列出我的待办和日程"`)
- `COMPLEX_PLANNING_OR_WRITE` (e.g., create, modify, reschedule, cancel, clear, delete, or analytical progress reviews)
- `MULTI_APP_COLLABORATION`
- `AMBIGUOUS_OR_ELLIPTICAL` (short multi-turn follow-ups referencing prior turns without explicit read-only clarity)

In strict **`LOCAL`** mode (when `localModelSupportsWriteTools == false`), write/delete/high-risk tasks are conservatively blocked upfront (`LOCAL_WRITE_UNSUPPORTED`) with an explicit explanation — preventing compact local models from hallucinating completed writes. Routing never replaces `SecureToolExecutor` permission/schema/approval enforcement.

Every routing decision emits a privacy-safe `RoutingDecision`:
- `requestedMode`, `target` (`LOCAL_RULE` / `LOCAL_LLM` / `CLOUD_LLM` / `BLOCKED`)
- `selectedProviderLabel`, `actualModelName`, `complexity`, `reasonCode`
- `didFallback`, `fallbackReasonCode`, `networkAvailable`, `localModelState`, `cloudConfigured`
- **Privacy Guarantee**: `RoutingDecision` NEVER records full user prompts, API keys, private memory bodies, or sensitive tool arguments.

---

## 3. Unified `ModelRoutingPolicy`, Linearized `CloudRequestPermit` & Immutable Task Ceiling (Phase 3.7.1 -> 3.7.2)

All 4 external-model request origins (`FOREGROUND_CHAT`, `FOREGROUND_FALLBACK`, `BACKGROUND_PROACTIVE_AI`, `CONNECTION_TEST`) are guarded uniformly by `DefaultModelRoutingPolicy`, `PolicyEnforcingCloudModelProvider`, and `PermitAwareCloudModelProvider` (`OpenAiCompatibleModelProvider`):

- **Immutable Task Authorization Ceiling (`TaskAuthorizationContext` / `TaskAuthorizationHandle`)**: Captured once at task creation with `createdRoutingMode`, `cloudAllowedAtCreation`, `cloudFallbackAllowedAtCreation`, `createdPolicyRevision`, `boundProviderFingerprint`, and opaque `boundCredentialRevision`. Runtime updates can **ONLY restrict or permanently revoke** a running task — never retroactively grant cloud access to a task created under `LOCAL` or unauthorized `LOCAL_FIRST`, and never resurrect an old task if cloud mode is later re-enabled after revocation. Users can explicitly start a new message/task under the new settings.
- **Linearized Request-Level Permit (`CloudRequestPermit`)**: Every outbound HTTP/SSE request (including Stage 1 & Stage 3 of `testConnection` and pre-output streaming fallbacks) acquires a unique permit binding `requestId`, `taskRunId`, `origin`, `policyRevision`, `providerFingerprint`, and `credentialRevision` through explicit states (`DENIED`, `REGISTERED`, `IN_FLIGHT`, `CANCELLED`, `COMPLETED`):
  1. Acquire permit under fast in-memory `stateLock` (`REGISTERED`).
  2. Prepare `HttpURLConnection` in memory & attach asynchronous `conn.disconnect()` cancellation hook.
  3. **Linearization Point (`permit.tryEnterNetworkSend()`)**: Atomically transitions `REGISTERED -> IN_FLIGHT` under `stateLock` immediately before opening `conn.outputStream` (never holding `stateLock` across blocking socket I/O). If revocation won the race, transitions fail with zero network bytes sent.
  4. On revocation (`routingMode`, `allowCloudFallbackInLocalFirst`, `privacyRequiresLocalOnly`, `providerFingerprint`, or `credentialRevision` change), `DefaultModelRoutingPolicy` marks matching permits `CANCELLED` under `stateLock` and executes socket `disconnect()` hooks strictly outside the lock so user revocation is never blocked by slow network reads.
  5. `finally` guarantees `permit.completeOrRelease()` across normal completion, HTTP errors, timeouts, revocations, and coroutine cancellations (zero permit leaks).
- **Independent Opaque `credentialRevision`**: Rotating, replacing, or clearing ONLY the API Key (even with identical provider/URL/model) increments `KeystoreSecretStore.credentialRevision()` and notifies `DefaultModelRoutingPolicy`, immediately revoking old tasks (`CLOUD_CREDENTIAL_CHANGED`) and preventing silent reuse of the new key. Plaintext API keys are never embedded in task authorizations, logs, UI, or reports.
- **Objective Network Limitation**: Once a request has linearized into `IN_FLIGHT` and transmitted payload bytes over TCP/TLS to an external API, cancellation aborts the local stream and blocks all subsequent turns/tools, but the client cannot recall data already received by the remote server.
- Deterministic local rules and active on-device LLM inferences are unaffected by unrelated cloud configuration changes or single-task cancellations.

---

## 4. Safe Post-Failure Fallback Gate (Section 9.1)

When an on-device run fails at runtime, `HybridModelRouter.evaluateFallbackAfterLocalFailure(...)` enforces a hard safety gate before any automatic retry on Cloud:

1. **Strict Local Mode (`mode == LOCAL`)**: ALWAYS blocked (`STRICT_LOCAL_MODE_NO_FALLBACK`).
2. **Side-Effect / Uncertain-Write Guard (`hadSideEffects || hasUncertainWrite`)**: ALWAYS blocked (`FALLBACK_BLOCKED_SIDE_EFFECTS_OR_UNCERTAIN`). Once any write/side-effect tool has been dispatched or outcome is uncertain, PAOS NEVER replays the original task to Cloud — preventing duplicate notes, todos, or calendar events.
3. **Partial Visible Output Guard (`producedVisibleOutput`)**: Blocked (`FALLBACK_BLOCKED_PARTIAL_OUTPUT_ALREADY_EMITTED`) to prevent silently regenerating a half-streamed answer on another provider.
4. **Privacy & User Consent Guards**: Blocked if `privacyRequiresLocalOnly`, or if `mode == LOCAL_FIRST && !allowCloudFallbackInLocalFirst`, or if Cloud is unconfigured/offline.
5. **Re-Authorization on Safe Fallback**: When safe pre-side-effect fallback to Cloud IS allowed, `AgentSessionController` resets local-only context and re-runs full foreground **Cloud Memory Egress** and **Cloud Data Egress** authorization before contacting the Cloud endpoint — never leaking local-only memories to Cloud.

---

## 4. Compatibility with Long-Term Memory & Proactive Scheduled Tasks

- **Long-Term Memory (`paos_memory.db`)**:
  - When routed to `LOCAL_LLM`, active local memories can be retrieved on-device (respecting the global `memoryEnabled` switch and live revocation checks) with zero cloud upload and no cloud-egress prompt.
  - Switching between Local and Cloud providers changes `providerFingerprint`, automatically isolating in-memory conversation history so private local context cannot silently cross into a cloud request.
- **Proactive Scheduled Tasks (`ProactiveTaskEngine`)**:
  - Deterministic **`RULE`** tasks continue running 100% offline in all modes (zero model HTTP requests).
  - Background **`AI`** tasks enforce the unified **`ModelRoutingPolicy`** (`ModelRequestOrigin.BACKGROUND_PROACTIVE_AI`):
    - In **`LOCAL`** mode: blocked and recorded as `TaskRunStatus.SKIPPED` (`STRICT_LOCAL_BACKGROUND_DEFERRED`).
    - In **`LOCAL_FIRST`** mode with `allowCloudFallbackInLocalFirst == false`: blocked and recorded as `TaskRunStatus.SKIPPED` (`LOCAL_FIRST_BACKGROUND_CLOUD_NOT_AUTHORIZED`) — zero silent cloud bypass.
    - If cloud authorization is revoked mid-run during a multi-turn background AI task, the active cloud socket and subsequent turns are immediately cancelled.

---

## Phase 3.8 (`v0.4.8`) Router Refinement

- **Interrogative Schedule Queries**: Added explicit interrogative read cues (`什么安排`, `哪些安排`, `有什么安排`, `有哪些安排`) and tightened `MUTATING_WRITE_PATTERNS` lookbehind so natural queries such as `"我今天下午有什么安排吗？"` classify as `SIMPLE_READ_TOOL` (`calendar`, routed to `LOCAL_LLM` in `LOCAL` / `LOCAL_FIRST` / `AUTO`), while mutating/destructive expressions (`"帮我安排今天下午的会议"`, `"把今天的日程改到明天"`, `"删除这个会议"`, `"取消下午的安排"`) continue to classify strictly as write/delete and remain `BLOCKED` (`LOCAL_WRITE_UNSUPPORTED`) in strict `LOCAL` mode.
