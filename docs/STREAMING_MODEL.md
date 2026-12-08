# PAOS Streaming Model & Real-Time Agent Events (`v0.4.4`)

Phase 3.4 adds OpenAI-compatible Server-Sent Events (SSE) streaming and a lightweight real-time `AgentRunEvent` observation channel while preserving all existing `SecureToolExecutor`, write approval, idempotency, and cloud data egress guarantees.

---

## 1. OpenAI-Compatible SSE Streaming (`model-openai-compatible`)

`OpenAiCompatibleModelProvider` now implements `ModelProvider.completeStream(...)` alongside the existing non-streaming `complete(...)` method.

### 1.1 Request & Transport Behavior
- Enabled by default (`streamingEnabled: Boolean = true`, can be configured to `false` for non-streaming fallback or testing).
- Sends `"stream": true` in the OpenAI Chat Completions JSON body and `Accept: text/event-stream, application/json`.
- Maintains all Phase 1/1.1 HTTPS security invariants:
  - Strict TLS/HTTPS (non-loopback HTTP rejected), HTTP redirects (`3xx`) blocked (`instanceFollowRedirects = false`), Bearer token redacted from all errors and logs.
  - If an endpoint responds with `Content-Type: application/json` (e.g., non-streaming proxy or legacy mock), `completeStream` seamlessly parses the JSON completion response and emits its text through `onTextDelta` without failing.

### 1.2 Incremental SSE Parsing Rules
- Parses `data: <payload>` lines incrementally until `data: [DONE]`:
  - **Incremental text**: reads `choices[0].delta.content` and emits non-empty chunks via `onTextDelta(delta)`.
  - **Hidden thinking suppression**: `delta.reasoning_content` / `delta.reasoning` / `delta.thinking` fields are **not** emitted to the user-facing chat stream.
  - **Incremental `tool_calls` aggregation**: accumulates multi-chunk `delta.tool_calls[]` entries keyed by `index`, merging `id`, `function.name`, and fragmented `function.arguments` strings across SSE chunks.
  - **Multiple tool calls**: supports multiple tool calls in a single assistant turn (indexed `0, 1, ...`).
  - **Wait for complete generation**: NO tool call is dispatched to `SecureToolExecutor` until the entire SSE stream completes cleanly and each accumulated `function.arguments` JSON is parsed and validated against the tool's `inputSchema`.
  - **Truncated / interrupted stream handling**: if the HTTP stream ends without `[DONE]` and without a valid `finish_reason`, `completeStream` fails explicitly (`MODEL_STREAM_INTERRUPTED` / error) rather than silently fabricating a complete answer or dispatching half-generated tool arguments.

### 1.3 Safe Pre-Output Fallback to Non-Streaming
- If the provider explicitly rejects `"stream": true` (HTTP `400` / `422` / `501` mentioning streaming unsupported) **before producing any text delta or tool call chunk**, `OpenAiCompatibleModelProvider` performs **at most one** safe fallback call to non-streaming `complete(...)`.
- Once **any** text chunk or tool-call chunk has been emitted, automatic retry/fallback is strictly forbidden so partial output is never duplicated or corrupted.

### 1.4 Cancellation & Timeout Semantics
- Cancelling the active coroutine (`Stop Generation` button) immediately disconnects the underlying `HttpURLConnection` (`invokeOnCancellation { conn.disconnect() }`) and aborts any pending read.
- **No late dispatch**: remaining unexecuted tool calls in the turn are halted immediately.
- **Preserved partial state**: already streamed assistant text is kept with a `Cancelled / 已中止` badge, and already completed tool records remain visible.
- **Write safety preserved**: if cancellation happens *after* a write tool has already been dispatched across Binder/mTLS, `SecureToolExecutor` preserves `OUTCOME_UNKNOWN` and `PendingWriteJournal` protection — never falsely claiming cancellation undid a committed write.

---

## 2. Real-Time Agent Execution Events (`AgentRunEvent`)

`AgentRuntime` exposes a lightweight `events: SharedFlow<AgentRunEvent>` (`extraBufferCapacity = 64`, `DROP_OLDEST` for non-critical delta backpressure) emitted exclusively from real runtime state transitions — never fabricated steps or fake percentages.

| Event | Meaning |
| --- | --- |
| `RunStarted` | A new agent run (`runId`) started. |
| `ModelStarted` | Outgoing LLM turn (`stepIndex`) initiated. |
| `ModelTextDelta` | Incremental assistant text chunk received from SSE stream. |
| `ModelCompleted` | LLM turn finished (`finishReason`, `toolCallCount`). |
| `ToolCallPrepared` | Model requested a tool call (`appId`, `appName`, `toolName`, `sideEffect`). |
| `ToolApprovalRequired` | Write tool suspended awaiting human approval (`ApprovalGate`). |
| `ToolExecutionStarted` | Approved/read tool dispatched to `SecureToolExecutor`. |
| `ToolExecutionCompleted` | Tool finished (`status`, `durationMs`, `outcomeUncertain`, `cloudEgressBlocked`). |
| `ToolBusinessRejected` | Tool executed cleanly at transport level but rejected the business mutation with confirmed zero write (`BUSINESS_REJECTED`, `-32009`). |
| `DataEgressRequired` | Tool output suspended awaiting one-time cloud egress consent (`CloudEgressPrompt`). |
| `RunCompleted` | Agent run completed normally. |
| `RunFailed` | Agent run terminated with sanitized error (`errorCode`, `message`). |
| `RunCancelled` | Agent run cancelled by user, session switch, or revocation (includes `partialAssistantText`). |

### Safety & Lifecycle Guarantees
- **Zero secret/private leakage**: `AgentRunEvent` carries metadata only (`runId`, `appId`, `appName`, `toolName`, `status`, `durationMs`, sanitized error codes) — never API keys, raw private note/event/todo bodies, or raw arguments.
- **Session isolation**: `AgentSessionController` filters all incoming events by both `runId` and `sessionGeneration`, ensuring late events from cancelled/switched sessions can never mutate the current chat UI.
- **UI coalescing**: `ModelTextDelta` chunks are coalesced in `AgentSessionController` (~50ms flush window) into a single live assistant message bubble, surviving Android `Activity` recreation (e.g., rotation or live language switch).

---

## 3. Unified Tool Result Semantics (`BUSINESS_REJECTED`, `-32009`)

Phase 3.4 resolves the Phase 3.3 P1 gap by distinguishing **transport/tool invocation success** from **business write success** generically across `protocol-core`, `network-core`, `phone-gateway`, `transport-https`, `SecureToolExecutor`, and `AgentRuntime` — with **zero app-specific hardcoding**:

1. **Execution succeeded** (`SUCCESS`).
2. **Business rejected & confirmed NOT written** (`BUSINESS_REJECTED`, AAP/Device error code `-32009`):
   - `SecureToolExecutor` clears `PendingWriteJournal` and removes any pre-dispatch `APPROVED_IN_FLIGHT` remote ledger record — **never** marking `CONFIRMED_SUCCESS`.
   - Structured conflict/revision details (`errorDetails`) still pass through the standard `CloudEgressPolicy` gate (`METADATA` classification). If the user denies cloud egress for those details, `AgentRuntime` withholds `errorDetails`, sets `writeCommitted = false`, and records status `BUSINESS_REJECTED` (**never** `SUCCESS_EGRESS_DENIED`).
   - Allows the user/model to re-submit with corrected parameters (e.g., rescheduled slot, refreshed `expectedRevision`, or explicit `allowOverlap=true`) under a fresh approval/idempotency key, distinct from same-key idempotent retry.
3. **Permission or approval denied** (`DENIED_PERMISSION` / `DENIED_APPROVAL`).
4. **Execution failed** (`EXECUTION_FAILED`).
5. **Execution outcome unknown** (`OUTCOME_UNKNOWN`).
6. **Execution succeeded but return data unauthorized** (`SUCCESS_EGRESS_DENIED`).
7. **Multi-step partial completion** (explicit per-tool status list in `CollapsibleToolStepsCard`).
