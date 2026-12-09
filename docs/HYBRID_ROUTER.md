# PAOS Hybrid Model Router (`docs/HYBRID_ROUTER.md`)

Phase 3.7 (`v0.4.7`) introduces a deterministic, explainable, pure-JVM **`HybridModelRouter`** (`android/agent-core/src/main/kotlin/com/paos/agent/core/HybridModelRouter.kt`) that unifies PAOS's three-tier intelligence stack inside the single existing `AgentRuntime`:

```text
User Request
  ├──► Tier 1: Deterministic Local Rules (zero LLM, zero network)
  │            e.g., local memory listing, explicit memory capture, offline Rule proactive tasks
  ├──► Tier 2: On-Device LLM (LiteRT-LM / Qwen2.5-1.5B-Instruct, zero network)
  │            e.g., simple chat, summarize/translate, single-APP READ_ONLY tool queries
  └──► Tier 3: Cloud LLM (OpenAI-compatible HTTPS + SSE)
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

## 2. Explainable Complexity Classification & Structured Routing Audit

`HybridModelRouter.classifyTaskComplexity(...)` classifies requests deterministically into 5 buckets using structural signals (APP domain counts, text-transform framing, write/planning cues, and estimated context length vs. `localModelMaxContextChars`) rather than naive single-keyword matching:

- `SIMPLE_CHAT`
- `SUMMARIZE_OR_TRANSLATE`
- `SIMPLE_READ_TOOL`
- `COMPLEX_PLANNING_OR_WRITE`
- `MULTI_APP_COLLABORATION`

Every routing decision emits a privacy-safe `RoutingDecision`:
- `requestedMode`, `target` (`LOCAL_RULE` / `LOCAL_LLM` / `CLOUD_LLM` / `BLOCKED`)
- `selectedProviderLabel`, `actualModelName`, `complexity`, `reasonCode`
- `didFallback`, `fallbackReasonCode`, `networkAvailable`, `localModelState`, `cloudConfigured`
- **Privacy Guarantee**: `RoutingDecision` NEVER records full user prompts, API keys, private memory bodies, or sensitive tool arguments.

---

## 3. Safe Post-Failure Fallback Gate (Section 9.1)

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
  - Background **`AI`** tasks explicitly check the user's active `ModelRoutingMode`: when **`LOCAL`** mode is selected, background AI tasks are **strictly blocked from calling Cloud** and recorded as `TaskRunStatus.SKIPPED` (`STRICT_LOCAL_BACKGROUND_DEFERRED`), because PAOS does not keep a 1.5 GB on-device LLM permanently resident in Android background workers and never silently bypasses strict Local Mode via Cloud.
