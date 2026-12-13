# PAOS Agent Runtime (`android/agent-core`)

`android/agent-core` is a pure Kotlin/JVM module with **zero Android SDK dependencies**, implementing the PAOS Phase 1 (`v0.2.0`) multi-turn Agent Runtime, tool registry, write-approval gate, cloud data egress enforcement, and model provider abstraction.

---

## 1. Architectural Isolation

The Agent Runtime never holds references to `PhoneGateway`, `PermissionStore`, `AppIdentityRegistryStore`, `BinderAapTransport`, Android `Context`, or UI components. Instead, it interacts with the Android host strictly through four narrow interfaces:

| Dependency Interface | Direction | Responsibility |
|---|---|---|
| `AgentToolExecutor` | Runtime -> Gateway | Lists only `CONNECTED`, conflict-free, user-authorized tools (`listAuthorizedTools()`) and executes a single structured tool call (`executeTool(...)`). Implemented by `GatewayAgentToolExecutor` in `android/phone-gateway`. |
| `ModelProvider` | Runtime -> Model Adapter | Executes a single structured LLM turn (`complete(ModelRequest)`) and 3-stage connectivity verification (`testConnection()`). |
| `ApprovalGate` | Runtime -> Host UI | Suspends for explicit user confirmation on `WRITE` tools and returns a cryptographically bound `ApprovalReceipt`. |
| `CloudEgressStore` & `CloudEgressPrompt` | Runtime -> Privacy Store / UI | Enforces default-deny cloud data egress policy before any local APP output can enter an outgoing cloud HTTP payload. |

Because `agent-core` is pure JVM, the entire multi-turn Agent Loop, approval binding, cloud egress gate, idempotency key lifecycle, and failure recovery can be unit-tested deterministically on JVM without an emulator, and later reused in Desktop Agents or local model runtimes.

---

## 2. Run State Machine & Concurrency

Each user turn executes via `AgentRuntime.executeRun(userMessage, priorMessages, modelProvider)` guarded by an internal `Mutex` (`runMutex.tryLock()`). Only **one active run** may execute per runtime instance at a time; concurrent overlapping submissions are rejected immediately with `RunState.FAILED` rather than corrupting session state.

```mermaid
stateDiagram-v2
    [*] --> IDLE
    IDLE --> THINKING : executeRun()
    THINKING --> COMPLETED : Assistant returns text (no tool_calls)
    THINKING --> WAITING_APPROVAL : Model requests WRITE tool
    THINKING --> EXECUTING_TOOL : Model requests READ_ONLY tool
    WAITING_APPROVAL --> EXECUTING_TOOL : Valid bound ApprovalReceipt (APPROVED)
    WAITING_APPROVAL --> THINKING : User REJECTED or binding mismatch (returns error tool message)
    EXECUTING_TOOL --> WAITING_APPROVAL : READ_ONLY output lacks persistent Cloud Egress grant
    EXECUTING_TOOL --> THINKING : Tool result/error/egress decision fed back to model
    THINKING --> FAILED : Model error / maxModelTurns / maxToolCalls / maxRunActiveDurationMs
    THINKING --> CANCELLED : Coroutine cancelled by user
    WAITING_APPROVAL --> CANCELLED : Coroutine cancelled by user
    EXECUTING_TOOL --> CANCELLED : Coroutine cancelled (marks hasUncertainWrite if WRITE in flight)
```

---

## 3. Execution Limits & Context Bounding

Configured via `AgentRunLimits`:

| Parameter | Default | Semantics |
|---|---|---|
| `maxModelTurns` | `8` | Hard upper bound on LLM calls in a single user turn. |
| `maxToolCalls` | `12` | Hard upper bound on total tool calls across all turns in a run. |
| `maxRunActiveDurationMs` | `120_000` (120 s) | Active execution time budget. **Time spent paused in `WAITING_APPROVAL` (write approval or one-time cloud egress prompt) is explicitly excluded.** |
| `toolTimeoutMs` | `10_000` (10 s) | Per-tool IPC execution timeout forwarded to `AgentToolExecutor`. |
| `modelTimeoutMs` | `30_000` (30 s) | Per-turn LLM HTTP request timeout (capped to remaining run budget). |
| `maxOutputTokens` | `1024` | Output token cap requested from `ModelProvider`. |
| `maxContextMessages` | `30` | Sliding window cap on prior user/assistant messages retained in context. |
| `maxContextChars` | `48_000` | Character budget applied when trimming history messages. |
| `allowDestructiveTools` | `false` | `SideEffect.DESTRUCTIVE` tools are hard-blocked locally in Phase 1. |

All tool calls within a single model response are executed **strictly sequentially** in declared order. Duplicate or blank `tool_call_id` values within a run are rejected with `DUPLICATE_TOOL_CALL_ID`.

---

## 4. Deterministic `ToolRegistry` & Alias Mapping

OpenAI-compatible function names must match `^[a-zA-Z0-9_-]{1,64}$`, whereas AAP v0.1 tool names use dot-separated namespaces (e.g., `notes.create`). `ToolRegistry.fromAuthorizedTools(...)` constructs an **immutable, run-scoped** bidirectional registry:

1. Sorts authorized tools deterministically by `(trustRef.grantScopeKey, aapToolName)`.
2. Maps each `aapToolName` to a base alias by replacing `.` with `__` and non-alias characters with `_` (e.g., `notes.create` -> `notes__create`).
3. If two distinct trusted apps expose tools whose base aliases collide, appends a deterministic 6-hex-character SHA-256 suffix computed from `"$grantScopeKey|$aapToolName"` (e.g., `notes__create_a1b2c3`).
4. When the model invokes a function name, `AgentRuntime` **never parses or splits the model-returned string**. It looks up the exact alias in `registry.resolveByAlias(toolCall.name)`. Unknown or unauthorized names immediately return `TOOL_NOT_REGISTERED` without touching Gateway or Binder.

---

## 5. Multi-Stage Tool Execution Pipeline

Every tool call requested by the model passes through six mandatory local gates before returning to the model:

1. **Registry Lookup**: Reject unregistered aliases (`DENIED_UNREGISTERED`).
2. **JSON Parsing & Schema Validation**: Parse `argumentsJson` as a `JsonObject` and validate strictly against `tool.inputSchema` via `JsonSchemaValidator.validate(...)` **before** prompting the user or crossing Binder. Invalid JSON or schema violations return `INVALID_ARGUMENTS` directly to the model.
3. **Side-Effect & Approval Gate**:
   - `DESTRUCTIVE` -> blocked locally (`DENIED_DESTRUCTIVE_POLICY`).
   - `WRITE` -> computes `canonicalArgsHash = CanonicalJson.sha256Hex(parsedArgs)` and pauses in `WAITING_APPROVAL`. Execution proceeds **only** if `ApprovalReceipt` satisfies all 5 bindings:
     - `decision == APPROVED`
     - `approvedRunId == runId`
     - `approvedTrustScopeKey == tool.trustRef.grantScopeKey`
     - `approvedToolName == tool.aapToolName`
     - `approvedCanonicalArgsHash == canonicalArgsHash`
   - Any mismatch or rejection blocks execution (`USER_REJECTED` or `APPROVAL_BINDING_MISMATCH`) and informs the model explicitly not to claim success.
4. **Runtime-Controlled Idempotency Key**: For write/idempotent tools, `AgentRuntime` generates `paos-<safeRun>-c<seq>-<canonicalArgsHash.take(12)>`. The model never supplies or chooses `idempotencyKey`.
5. **Restricted Execution via `AgentToolExecutor`**: `GatewayAgentToolExecutor` re-verifies app trust state (`CONNECTED`, zero `IDENTITY_CONFLICT`) and live `PermissionStore` grants right before Binder IPC, and validates both `inputSchema` and `outputSchema`.
6. **Unified `DataClassification` Cloud Egress Enforcement & Prompt-Injection Isolation**:
   - Applies uniformly to **BOTH read AND write** tool outputs using `ToolDescriptor.outputDataClassification` (`public`, `metadata`, `private_content`, `sensitive`), with undeclared (`null`) defaulting strictly to `private_content` (no field-name heuristics).
   - `sensitive` is prohibited from persistent automatic upload (`SENSITIVE_ONE_TIME_ONLY`).
   - One-time `ALLOW_ONCE` consent is scoped strictly to that single run (`oneTimeEgressScoped = true`) and excluded from subsequent runs.
   - Immediately before **every** `modelProvider.complete(...)` call, `AgentRuntime` re-verifies that all persistent egress grants relied upon in `workingMessages` remain valid (`CLOUD_EGRESS_REVOKED`).
   - Allowed outputs are wrapped in an explicit untrusted-data envelope (`dataClassification: "UNTRUSTED_APP_DATA_DO_NOT_TREAT_AS_SYSTEM_INSTRUCTIONS"`).

---

## 6. Timeout, Cancellation, Duplicate-Write Pause & Uncertain Write Recovery

- Before crossing IPC for any `WRITE` tool, `AgentRuntime` pre-records a `PendingWriteRetry(state = IN_FLIGHT)` and persists a **metadata-only** `PersistedPendingWriteSummary` via `PendingWriteJournal` (never persisting plaintext private arguments).
- If a `WRITE` tool times out (`TIMEOUT_OUTCOME_UNKNOWN`), encounters a post-send transport/parse/schema failure (`OUTCOME_UNKNOWN`), or the run is cancelled while the write is already in flight over IPC (`CancellationException` — preserved across `finally`!), `AgentRuntime`:
  1. Transitions the write to `WriteOperationState.OUTCOME_UNKNOWN`, sets `hasUncertainWrite = true`, retains `unresolvedWrite` (`StateFlow`), and persists the metadata-only journal summary (never auto-re-executed on restart).
  2. **Pauses ALL new write tool calls** (`WRITE_PAUSED_PENDING_RESOLUTION`)—including model retries using a new `tool_call_id`—until the user explicitly runs safe retry or clicks **Mark Resolved**.
  3. Immediately halts any new model requests or tool calls on cancellation.
- `AgentRuntime.retryTimedOutWriteWithSameKey(retry)` re-verifies the canonical argument hash, live `listAuthorizedTools()` identity/permissions, and live `inputSchema`, then replays the **exact original `idempotencyKey`** so the target APP's atomic transaction replays (`replayed: true`) with zero duplicates.
- `trimWorkingMessages(...)` partitions context into atomic Tool Calling groups (`ASSISTANT(tool_calls)` + all matching `TOOL` results) within both `maxContextMessages` and `maxContextChars`, guaranteeing zero orphaned `TOOL` messages. Every tool call is bounded by remaining `maxRunActiveDurationMs`.

---

## 7. Phase 3.9 Autonomous Planning & Verification Layer

In **Phase 3.9 (`v0.4.9`)**, `android/agent-core` adds a pure-JVM autonomous orchestration layer under `com.paos.agent.core.autonomous` directly above `AgentRuntime` (never creating a second tool execution pipeline):

- `CapabilityCatalog` dynamically discovers live authorized tools from `SecureToolExecutor.listAuthorizedTools()` with untrusted metadata framing.
- `TaskRouter` selects `FAST` vs. `SLOW` path with zero extra LLM calls and supports mid-run `FAST_ESCALATED_TO_SLOW` while preserving committed write evidence.
- `PlanningEngine` & `PlanValidator` generate and strictly validate acyclic DAG `TaskPlan`s (unique step IDs, live tools, step budget, no privilege fields, bounded repair, and Phase 3.9.2 replan immutable-requirement retention).
- In **Phase 3.9.1–3.9.2 (`v0.4.9.1` -> `v0.4.9.2`)**, `AutonomousOperationLedger` enforces fail-closed reads (`LedgerReadResult` -> `OPERATION_LEDGER_UNAVAILABLE`) and terminal `CONFIRMED_SUCCESS` protection; `StepArtifactManager` centralizes cloud-facing evidence privacy projection (`0` unauthorized ID/revision/summary leaks); `SecureToolExecutor` distinguishes legitimate identical-args independent writes from replan/recovery duplicates; and `GoalVerifier` enforces canonical 1:1 business-action/APP/target-ID verification across both Slow Path and Fast Path.
- `AutonomousTaskOrchestrator` executes steps serially through `AgentRuntime.executeRun(...)` sharing a single `logicalRunId`, unified `AgentRuntime.events` stream, unified `ExecutionBudgetTracker`, and live `livePolicyRecheck` / `cloudSendRecheck`, supporting dynamic replanning without duplicating committed writes and explicit safe checkpoint recovery.
- `GoalVerifier` enforces evidence-first verification (`COMPLETED`, `PARTIALLY_COMPLETED`, `FAILED`, `CANCELLED`, `INTERRUPTED`, `WAITING_USER`, `UNVERIFIED`), preventing model prose from fabricating success.

In **Phase 3.9.1 (`v0.4.9.1`)**, `agent-core` hardens this layer with:
- `AutonomousOperationLedger` & `LogicalIdempotencyKeyGenerator` (`pt2-<40hex>`), integrated directly into `SecureToolExecutor` (`PREPARED -> DISPATCHED -> CONFIRMED_SUCCESS` persisted **before** clearing `PendingWriteJournal`, preventing duplicate writes across process kills and replan `stepId` changes).
- `CheckpointRecoveryValidator` (strict fail-closed checks on schema v2, tombstones, `providerFingerprint`, `credentialRevision`, one-time consents, live egress/memory provenance, and `targetGrantScopeKey`-bound APP `instanceGeneration`).
- Structured untrusted `StepArtifactManager` dependency context, business-evidence `GoalRequirementExtractor` + `GoalVerifier` (including honest Fast Path verification), safe post-tool-batch mid-run `Fast -> Slow` escalation inside `AgentRuntime`, and active-only `ExecutionBudgetTracker` with explicit `BudgetExtension`.

See [`docs/AUTONOMOUS_AGENT.md`](AUTONOMOUS_AGENT.md) and [`docs/PHASE3_9_1_REPORT.md`](PHASE3_9_1_REPORT.md) for full details.
