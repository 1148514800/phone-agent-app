# PAOS Agent-Native APP Development Guide

Use `android/agent-sdk`, `android/app-locale` and [AAP v0.1](../protocol/SPEC.md) to expose a standalone app to **Phone Agent v0.8.0** (`versionCode=34`). Start with [Todo](../android/apps/todo) for a local write, [Calendar](../android/apps/calendar) for revision checks and [Alarm](../android/apps/alarm) for a separately verifiable system action. The existing [AI Camera](../android/apps/camera) and [AI Gallery](../android/apps/gallery) handoffs illustrate foreground work.

Ordinary AAP discovery, consent, invocation and schema validation need no new Agent Runtime branch, model provider or package-specific Phone Agent manifest entry. If task completion depends on an external effect, define how to verify that effect independently. See the [release report](PHONE_AGENT_0_6_0_REPORT.md), [Binder design](PHONE_AGENT_BINDER.md), [receipt checks](PHONE_AGENT_RECEIPTS.md) and [synthetic new-app test](PHONE_AGENT_SCALE.md).

---

## Read-only pilot in 0.8.0

[Expense](EXPENSE.md) shows a standalone ledger with three read tools. See [integration and discovery tests](PAOS_0_8_0_DISCOVERY.md). Register only the operations the assistant may call. Put filters, time zones, units, page limits, revision rules and private classifications in the owning APK. Keep first-party identity, instance generation, local grants, egress and receipts in the existing SDK and gateway. Test both initial package discovery without a bind and a targeted connection.

A local first-party reader may offer a `version` and an exact `sourceFact` string in its output schema. The producing app should derive the quote deterministically and exclude untrusted free text. Return an empty quote for pages. When a user requests a downstream creation, the model may use the literal `@sourceFact` as the entire content or description. The runtime substitutes the value before validation and explicit approval, then checks the read set again before dispatch. This is a conservative local convention within AAP 0.1. It cannot prove the meaning of arbitrary text, predicates or category choices. Avoid these field names for unrelated outputs. Test read denial, data changes, withdrawn grants and unsupported writes before enabling collaboration.

## 1. Create an Independent Android Application Module

1. Create `android/apps/<your-app>/` and add `include(":android:apps:<your-app>")` to `settings.gradle.kts`.
2. Configure `build.gradle.kts`:
   - Give your APP a unique `applicationId` (e.g., `com.paos.todo`) and independent Room database file (e.g., `paos_todo.db`).
   - Depend on `implementation(project(":android:agent-sdk"))` (which transitively provides `:android:protocol-core` and `:android:transport-binder`) and `implementation(project(":android:app-locale"))` for day-1 multi-language support (**Follow System / 简体中文 / English**).
   - Sign with the same first-party keystore (`paosDev`) and inject `PAOS_CERT_SHA256` into `BuildConfig` (mirroring `android/apps/todo/build.gradle.kts`).
3. Keep your APP **strictly least-privilege** in `AndroidManifest.xml`:
   - Do **NOT** request `INTERNET`, `QUERY_ALL_PACKAGES`, Accessibility, or Root unless your own standalone app truly requires network access.
   - Set `android:allowBackup="false"`.
   - Export your AAP Binder Service protected by the signature-level permission owned by Phone Agent:
     ```xml
     <service
         android:name=".agent.TodoAgentService"
         android:exported="true"
         android:permission="com.paos.permission.BIND_AGENT_APP">
         <!-- Optional. Match the logical appId returned by app/describe. -->
         <meta-data android:name="com.paos.aap.APP_ID" android:value="paos.todo" />
         <intent-filter>
             <action android:name="com.paos.action.AAP_SERVICE" />
         </intent-filter>
     </service>
     ```

The example uses Todo's identity to illustrate the contract. Give a new app its own package name, service and unique logical ID. The `com.paos.aap.APP_ID` entry belongs under the **service**. It is an optional Android discovery constraint. AAP still reports protocol version `0.1`. Older services without this entry remain discoverable.

The host queries the AAP service action and checks the installed component, package UID and signing certificate. It can then include the app in its inventory without starting the provider process. A declared ID must match `app/describe` and `tools/list`. A conflict or mismatch blocks the disputed route. The metadata cannot grant permission, certify that a service is available or define a successful business outcome.

Without a declared ID or a known component constraint, the host may need an additional live probe even during another app's targeted request. Keep metadata calls inexpensive. Avoid sensor access, long database work and network calls during service setup. Version and installation changes invalidate old routes. Disable or revoke grants through the permission center independently of connection state.

---

## 2. Register Trusted Application Identity (`AgentAapService`)

Subclass `AgentAapService` from `android/agent-sdk` and override `createDispatcher()` and `pinnedCertSha256()`:

```kotlin
class TodoAgentService : AgentAapService() {
    override fun createDispatcher(): AapDispatcher {
        val app = application as TodoApplication
        return TodoToolsFactory.createDispatcher(app.repository)
    }

    override fun pinnedCertSha256(): String? =
        BuildConfig.PAOS_CERT_SHA256.takeIf { it.isNotBlank() }
}
```

Security enforced automatically by `AgentAapService` on **every** Binder IPC call:
- Verifies Android `Binder.getCallingUid()` resolves exclusively to `com.paos.phoneagent`.
- Verifies the caller's signing certificate matches `pinnedCertSha256()`.
- Ignores any caller identity claimed inside JSON request payloads.
- Automatically persists a private per-APP `instanceGeneration` UUID (`paos_app_instance_lifecycle_v1`, exposed in `app/describe`) and fails closed (`null`) if persistence fails.
- Automatically enforces end-to-end `expectedAppInstanceGeneration` verification inside `AapDispatcher.handleToolsCall(...)` **strictly before** executing any tool handler, rejecting mismatched or unavailable generations with `-32010` (`APP_INSTANCE_CHANGED`) with zero business side effects. APPs whose database lifecycle can be rebuilt independently of `SharedPreferences` may optionally override `AgentAapService.databaseInstanceEpoch()`.

The **Apps** list can show a discovered provider before the user connects it. The gateway only exposes verified tools with the required live grants. Historical definitions from a disconnected app cannot authorize execution. An explicit refresh can request all providers.

---

## 3. Share a Single Room Database & Repository Between UI and Agent Tools

Never duplicate business logic or database access between your manual Compose UI and your AAP tool handlers.

- Define your Room entities (`todos` + `idempotency_records`) and DAOs in `data/`.
- Implement a single `Repository` (see [`TodoRepository.kt`](../android/apps/todo/src/main/kotlin/com/paos/todo/data/TodoRepository.kt)):
  - UI calls `observeAllTodos()`, `createTodoManual(...)`, `completeTodoManual(...)`.
  - AAP tools call `createTodoIdempotent(...)`, `listTodos(...)`, `getTodo(...)`, `completeTodoIdempotent(...)`.
- Enforce strict bounds on all text lengths, pagination (`limit` 1..50, `offset` 0..10000), calendar dates (`YYYY-MM-DD` via strict `LocalDate`), and **deterministic query ordering** so UI and Agent always see consistent results.
- Never access another PAOS APP's database directly. Cross-APP collaboration is always orchestrated through `PhoneGateway` + `AgentRuntime`.

---

## 4. Define AAP Tools with `AgentAppRegistry`

Use `AgentAppRegistry.builder(appId, appName, appVersion)` (see [`TodoToolsFactory.kt`](../android/apps/todo/src/main/kotlin/com/paos/todo/agent/TodoToolsFactory.kt)):

- **`appId`**: Stable logical identifier independent of package name (e.g., `"paos.todo"`). Must never collide with another app (`PhoneGateway` quarantines duplicate `appId`s as `IDENTITY_CONFLICT`).
- **Tool Naming**: Namespace by app domain (`todo.create`, `todo.list`, `todo.get`, `todo.complete`). `ToolRegistry` automatically maps dots to model-safe aliases (`todo__create`) with SHA-256 collision disambiguation.

### Permissions & Side Effects
- Define scoped permissions per app (e.g., `todo.read`, `todo.write`). Permissions are default-DENY and isolated per `TrustedAppIdentity.grantScopeKey`.
- Classify every tool's `SideEffect`:
  - `SideEffect.READ_ONLY`: `idempotency = IdempotencySpec(required = false, scope = "none")`.
  - `SideEffect.WRITE`: MUST set `idempotency = IdempotencySpec(required = true, scope = "caller_and_tool")`. The shared executor checks the applicable grant and a bound approval before dispatch. Some actions require explicit user confirmation even under autonomous execution.
  - `SideEffect.DESTRUCTIVE` also requires durable idempotency. The library blocks it by default. Interactive hosts may enable eligibility while retaining permissions and approval.

### Input & Output JSON Schemas
`AapDispatcher` and `PhoneGateway` both strictly enforce the AAP v0.1 JSON Schema subset (`JsonSchemaValidator`):
- Supported keywords: `type`, `properties`, `required`, `additionalProperties` (boolean), `minLength`, `maxLength`, `pattern`, `minimum`, `maximum`, `enum`, `items`, `minItems`, `maxItems`, `title`, `description`.
- Unsupported keywords (`$ref`, `oneOf`, `format`, etc.) fail fast at registration and discovery time.
- Always set `"additionalProperties": false` on object schemas so unexpected fields are rejected.
- Never silently substitute defaults for invalid parameter values; use `AapJsonNumbers.requireStrictInt(...)` when optional numeric fields are present.

### Data Privacy Classification (`outputDataClassification`)
Every `ToolDescriptor` should declare `outputDataClassification`:
- `DataClassification.PUBLIC`: non-private output safe to send to models.
- `DataClassification.METADATA`: minimal operational receipts containing only IDs, statuses, enums, counts, or timestamps (e.g., `todo.create` returning `{todoId, status, priority, createdAt}` and `todo.complete` returning `{todoId, status, alreadyCompleted, completedAt}`).
- `DataClassification.PRIVATE_CONTENT`: **mandatory for any output containing user-authored free text** such as titles, descriptions, or note bodies—even inside list endpoints (e.g., BOTH `todo.list` and `todo.get` declare `DataClassification.PRIVATE_CONTENT`!).
- `DataClassification.SENSITIVE`: credentials, financial, or medical secrets; automatic persistent cloud upload is prohibited by default.
- Undeclared (`null`) tools default strictly to `PRIVATE_CONTENT`.

---

## 5. Implement Atomic Write Idempotency

Every `WRITE` tool MUST commit its business write and its idempotency record inside a **single Room `database.withTransaction` block** (see `TodoRepository.createTodoIdempotent` and `TodoRepository.completeTodoIdempotent`):

1. Query `idempotency_records` by composite primary key `(callerId, toolName, idempotencyKey)`.
2. If found with the **same `requestHash`** (`ctx.canonicalArgsHash`): return the saved JSON output with `replayed = true` and **zero duplicate rows**.
3. If found with a **different `requestHash`**: throw `AapException(AapErrorType.IDEMPOTENCY_CONFLICT, ...)`.
4. If not found: perform the business write, build the minimal receipt JSON, insert into `idempotency_records`, and return `replayed = false`.
5. For state-transition tools like `todo.complete`, make repeat calls on already-completed records naturally idempotent (return `alreadyCompleted = true` without mutating `completedAt`).

---

### 5.1 Receipts and independent effects

Use a small, schema-validated result with a stable object ID and, for editable entities, a revision. Require the expected revision for conditional updates. A revision identifies a version of one object. The app instance generation identifies the whole underlying data lifecycle. Keep both checks.

For external work, commit a recoverable intent and idempotency record together, then reconcile the external system separately. A database transaction cannot include Android system registration. Report what was saved, what the external system accepted and what remains unresolved. A replay must preserve the original operation identity. Provide an authorized read path for current status when a saved receipt cannot reflect a later change.

| Responsibility | Where it belongs |
|---|---|
| Data, permissions, revisions, idempotency and accurate postconditions | The new app's repository, schemas and AAP handlers |
| Installation identity, Binder liveness, routing and current grants | The existing gateway and SDK |
| Bound approval, original operation, dispatch and receipt integrity | The existing secure executor and operation ledger |
| Extra proof of a domain outcome | A small trusted verifier for the exact app and tool contract, with counterexamples |

The verifier must distinguish a complete goal from a committed change with an unmet external requirement. An unknown provider cannot opt in by returning a familiar field name such as `registered`. If a source matters, verify identity, query coverage, pagination, revision and applicable time rules. Recheck the source after approval. Treat all returned user content as data. Keep local verification independent of authorization to send results to a model.

Never handle an uncertain write by creating another request with a fresh key. A same-key retry requires the original bound request and revalidation. After a process restart, a pending summary alone cannot restore consent. On upgrade, an old paired-device receipt may fail the stricter tool-definition comparison. Preserve its original record and check the owning app.

---

## 6. Standalone UI Requirements

Every PAOS APP must remain genuinely useful without Phone Agent:
- Build a clean Jetpack Compose + Material 3 UI (`MainActivity.kt`) observing `repository.observeAllTodos()` via `collectAsState`.
- Because UI and Agent share the same Room DB, items created by Agent appear immediately in your APP UI, and items created manually by the user are immediately visible to Agent tools (once authorized).

---

## 7. Testing & Security Acceptance Checklist for New APPs

Before shipping a new PAOS APP, verify all four test layers:

1. **JVM Unit Tests** (`src/test/`): validate parameter helpers, date/enum bounds, and stable `APP_ID` / permission constants (`TodoUnitTests`).
2. **In-Memory Room + `AapClient` Tests** (`src/androidTest/`): verify all tools via `InMemoryAapTransport`, `outputDataClassification` declarations, deterministic ordering, pagination, same-key replay (`replayed=true`), and `IDEMPOTENCY_CONFLICT` (`TodoRoomAndToolsTest`).
3. **Standalone Compose UI Tests** (`src/androidTest/`): verify independent launch, manual create, filter, and state updates (`TodoUiComposeTest`).
4. **Cross-APK Binder, Security & Cross-APP E2E Tests**:
   - Install `phone-agent-debug.apk` first, then your APK.
   - Verify `aapt2 dump permissions <your-apk>` contains zero unauthorized permissions (zero `INTERNET` for offline apps).
   - Verify `UntrustedCallerSecurityTest` gets `SecurityException` when attempting to bind to your service.
   - Verify Phone Gateway discovers your APP alongside `paos.notes` with completely isolated local permissions and cloud egress grants.
   - On an isolated test device, verify installation changes invalidate old routes without affecting another app. Keep the original signer and user data intact.
   - Exercise a service with and without the optional ID constraint. Test duplicate claims in a separate fixture run. Check default denial, late revocation, generation and tool-definition drift, disconnect before dispatch and a lost receipt after a real commit.
   - Count actual handler executions and read back the committed object. Validate that repeated recovery never creates another object and that denying cloud transfer does not undo the local result.
   - Verify private fields from your APP never appear in Logcat or in unauthorized cloud HTTP request bodies.

[GatewayScaleTest](../android/phone-gateway/src/test/kotlin/com/paos/gateway/GatewayScaleTest.kt) demonstrates discovery of a previously unknown app, a scripted runtime read through the secure executor, receipt checks and refusal after revocation. [DemandPayloadTest](../android/agent-core/src/test/kotlin/com/paos/agent/core/DemandPayloadTest.kt) measures the model-facing request separately. Both use synthetic peers. Verify Android package identity, real Binder delivery and any external effect independently.

## Foreground task handoff in AAP v0.1

AI Camera 0.7 demonstrates deferred work across apps. See [CameraToolsFactory](../android/apps/camera/src/main/kotlin/com/paos/camera/agent/CameraAgentService.kt), [the task store](../android/apps/camera/src/main/kotlin/com/paos/camera/agent/CameraTasks.kt) and [the grant check](../android/phone-agent/src/main/kotlin/com/paos/phoneagent/GrantCheckProvider.kt).

1. Register the signed SDK service and describe tools in both languages. Use strict schemas, explicit units and narrow permissions. Discovery and status queries must work without opening a sensor or contacting a model. Keep Android runtime permissions separate.
2. Persist each write and its receipt in one transaction. Scope idempotency to caller, tool, key and canonical arguments. Return an opaque `taskId` with `PENDING_HANDOFF` from prepare. Commands return `commandId`, `taskId`, expiry and `WAITING_FOREGROUND`. Replays return the original receipt. Query the result tool for current state.
3. Build the chat action from verified local business fields on the last write. Resolve the app by ID and grant scope. Launch its package for result with the verified `com.paos.taskId` extra. The receiver checks Android's calling package, signature, live task and expiry. Reject invalid targets without consuming the queue. A manual launch can offer an explicit claim. Never take launch components or extras from model prose.
4. Bind commands to the app instance, task and current camera session. Verify the caller's effective grants again at execution. The signed read-only grant check uses Binder identity, app instance and revocation time. Reject missing or stale authority even after regrant. Use the existing foreground connection path and respect vendor prompts.
5. Keep intent and scene content private. Send opaque receipts and explicitly classified measurements. Exclude images, credentials and raw capture data from AAP. An analysis request still requires a user tap in Camera before sampling and uploading a single frame.
6. Guard callbacks by session and request version. Preserve user edits and locks. Cancel unfinished work on expiry, cancellation and session loss. Report preview verification separately from exact still metadata and durable save. Only a successful save can complete a photo task. Require separate approval for a downstream Notes write.

### Camera command contract

| Tool | Required AAP grants | Inputs |
| --- | --- | --- |
| `camera.get_capabilities`, `camera.get_status`, `camera.get_task_result` | `camera.read` | Result takes a task ID |
| `camera.prepare`, `camera.cancel_task` | `camera.write` | Intent or task ID |
| `camera.set_parameters` | `camera.write`, `camera.control` | Task ID and a nonempty patch with `iso`, `shutterNs`, `ev` in stops, `focusDiopters`, `whiteBalance` or approximate `kelvin` |
| `camera.apply_policy` | `camera.write`, `camera.control` | Task ID and one discovered `goal` enum |
| `camera.analyze_scene` | `camera.write`, `camera.analyze` | Task ID and optional intent |
| `camera.prepare_vision` | `camera.write`, `camera.vision` | `intent` (1–400 characters) and `goal` from DESCRIBE, READ, EXTRACT, SUMMARIZE or QUESTION |
| `camera.get_vision_result` | `camera.read`, `camera.vision` | `taskId` from the vision receipt. Output is SENSITIVE. |

Use `autoIso`, `autoShutter`, `autoEv` or `autoFocus` set to true for individual resets and `whiteBalance=AUTO` for AWB. Omitted fields keep their existing control modes. For example, 1/250 s is `shutterNs=4000000`. A reset conflicts with a target for the same parameter. Validate hardware bounds against the active lens in the foreground.

Use the isolated emulator for `CameraTasksTest`, `CameraChatTest` and `CameraHandoffTest`. The last test requires Ranchu and explicit `cameraEmulatorCapture=yes` to take a test photo. `CameraLiveTest` requires a separate `cameraAcceptance=hardware` or `live` opt-in. The live mode uses the configured assistant provider and synthetic text only. Obtain permission before testing on a personal phone. See [verification scope](AI_CAMERA_0_6_REPORT.md).

### User-triggered result handoff (Camera 0.7)

A deferred tool returns a local receipt with `status=PENDING_HANDOFF`, `taskId`, `expiresAtMs` and a schema-constrained `resultTool`. Stop this turn at the receipt. Resolve the app via its trusted grant scope. Never treat a task receipt as evidence of recognition, a saved photo or a successful downstream write.

On **Read result and continue**, restore the user's request from the chat and require a read-only first call matching the original grant scope, tool and task ID. Stop on pending, cancelled, expired or denied results. Do not poll in the background. Keep results out of app intents. The assistant only receives text and structured fields through Binder. A completed vision response includes `sourceId`, `answer`, `uncertainty`, `needsConfirmation` and up to 20 `fields` entries. Each entry has an `item` and may include `date`, `time`, `end`, `zone`, `location`, `due`. A new analysis replaces the previous result. Use `camera.cancel_task` with write and vision permission to clear a vision task. Its 30-minute lifetime starts at preparation.

Keep foreground single-frame consent separate from permission to send recognized data to another model. Use one-time egress for sensitive results. Treat text inside the image as untrusted. Require explicit approval for downstream writes, including in autonomous mode. Block writes while clarification is required. Never infer missing scheduling information. Use a fresh user clarification and review the proposed write.

Run the paired `VisionHostTest` and `VisionWorkflowTest` fixtures via `scripts/e2e-verify.sh`. Their offline modes require the isolated Android emulator. Live testing requires separate explicit opt-in. Keep credentials out of shell arguments, logs and the repository. See [0.7 evidence and limits](AI_CAMERA_0_7_REPORT.md).

### Multi-step autonomous handoff, clarification & version isolation lifecycle (Camera 0.8 / 0.8.1)

Starting in AI Camera 0.8 and hardened in 0.8.1, foreground APP handoff, task-level uncertainty, precise clarification binding, sensitive-derived scrubbing, and result version isolation are first-class generic mechanisms inside `AgentRuntime`, `AutonomousTaskOrchestrator`, and `ClarificationMatcher`:

1. **`WAITING_HANDOFF` pause**: Any write tool returning `status=PENDING_HANDOFF` together with a schema-constrained `resultTool` pauses the entire autonomous task in `RunState.WAITING_HANDOFF` (`PlanStepStatus.WAITING_HANDOFF`, `GoalVerificationStatus.WAITING_HANDOFF`) and persists an encrypted `AutonomousTaskCheckpoint` (`PendingHandoffRef`). Downstream steps never execute prematurely, including in `FULL_AUTONOMOUS` mode.
2. **Idempotent checkpoint-backed resume & version isolation**: Resuming after user return reloads the persisted checkpoint (`CheckpointRecoveryValidator`), re-verifies live tool permissions, handoff expiry, provider/credential bindings, `instanceGeneration`, and operation ledger availability, and continues the original `taskId` and `AutonomousOperationLedger`. When a foreground tool re-analyzes and changes `sourceId` or `version`, stale ephemeral context is immediately purged, older version-bound clarifications are superseded, and programmatic write guards block duplicate creates (`VERSION_DRIFT_DUPLICATE_CONFIRMATION_REQUIRED`) or unauthorized overwrites of previously committed records (`VERSION_DRIFT_OVERWRITE_CONFIRMATION_REQUIRED`).
3. **End-to-end sensitive data protection**: Multiple sequential captures within one task are tracked as privacy-safe `VisionSourceRef` structural metadata (`handoffTaskId`, `sourceId`, `version`, `expiresAtMs`, structural missing-field codes). Raw AND derived `SENSITIVE` vision prose is excluded from persisted checkpoints, step summaries, standardized clarification questions, `StepArtifact`s, replanning prompts, and `recentBusinessObjects`. Re-reading prior captures across pauses always requires fresh one-time cloud egress consent, and `hasUntrustedExternalEvidence` stays sticky across steps, replans, and restarts to require explicit user approval for every downstream write.
4. **Cross-step uncertainty & precise clarification binding (`WAITING_CLARIFICATION`)**: Structural uncertainty metadata on `VisionSourceRef` persists across steps, replans, and restarts even if the model does not re-read `resultTool`. Schema-driven checks do not over-restrict plain content writes or date-only writes (`YYYY-MM-DD`). `ClarificationMatcher` binds each `UserClarificationEntry` to `(taskId, stepId, sourceId, version, confirmedFields, confirmedValues)`, supports partial clarifications by re-asking only remaining missing fields, separates `CLARIFICATION_ANSWER` / `CANCEL_TASK` / `NEW_TASK` / `GENERAL_CHAT`, requires concrete chosen values/indices (`resolvedConflictValue` / `resolvedConflictSourceIndex`) to unlock `FIELD_CONFLICT_RESOLUTION`, and verifies final write arguments against user-confirmed values before dispatch.
5. **Post-approval live vision re-verification, fail-closed item matching & virtual album boundaries (Gallery 0.5 / 0.5.1)**: `SecureToolExecutor` runs `preDispatchGuard` before approval, immediately after approval prior to write dispatch, and on Safe Retry (`retryUnresolvedWrite`), while `CheckpointRecoveryValidator` re-verifies vision sources on checkpoint resume — failing closed (`VISION_SOURCE_INVALIDATED` / `VISION_SOURCE_METADATA_MISSING` / `VISION_SOURCE_EXPIRED`) on tool-query exceptions, missing `sourceId`/`version`, revocation, expiry, or version drift. Unmatched multi-item writes pause with `AMBIGUOUS_VISION_ITEM_CONFIRMATION_REQUIRED`, user-chosen photo indices and conflict values are validated against final write arguments, mixed authorized + read-only vision sources fail closed, and virtual album tools (`gallery.album`, `DataClassification.PRIVATE_CONTENT`) always require explicit user approval even in `FULL_AUTONOMOUS` mode and enforce revision-checked undo (`BUSINESS_REJECTED` on stale rollbacks). See [0.8.1 closure report](AI_CAMERA_0_8_1_REPORT.md) and [AI Gallery 0.5.1 closure report](AI_GALLERY_0_5_1_REPORT.md).

## Offline scheduling example · PAOS Alarm 0.1

Build `:android:apps:alarm:assembleDebug` for a standalone app. For Binder tests, install the same-signed Phone Agent first. See [Alarm](ALARM_APP.md) and [its verification matrix](ALARM_0_1_REPORT.md).

- Keep `AlarmManager`, boot handling, audio and Android special access inside the APK that owns the user alarm. The gateway keeps its existing permissions. AAP grants govern new IPC requests. They do not own or cancel existing local work.
- Register bilingual descriptions and closed schemas using `AgentAppRegistry`. Use the input schema title for localized domain names such as `闹钟 / Alarm`. The local compact prompt can retain explicitly named dynamic domains in a multi-app query. Task preparation can narrow the candidate set before authorized tools are projected.
- Return a stable `id` in a write receipt for cross-turn references. Emit `revision`, require `expectedRevision` on edits, and include the private Room epoch in the SDK instance generation. Scope request keys by caller and tool. Store a canonical-argument digest with the durable intent before talking to a system API.
- Separate saved configuration, OS registration, active playback and observed completion. A saved row with `registered=false` must never be described as scheduled. Keep labels, timestamps and arbitrary URIs out of write-only receipts. Route deletion through existing destructive approval.
- Exercise cross-app discovery and subsequent permission changes using `AlarmBinderE2eTest`. Use the signed fixture and untrusted caller to check both layers of Binder enforcement. Use `scripts/alarm-host.gradle` only for host testing. Its framework shadows cannot verify OS dispatch or OEM locking behavior.

## Postconditions and assistant drafts

Alarm 0.1.1 illustrates a write that can commit before an external system accepts the request. Keep AAP 0.1 and return a small, schema-validated receipt. Verify the saved fields inside the owning app. A write-only grant must not reveal private fields. Evaluate the outcome against the trusted application and tool in the runtime, including replay and denied cloud transfer. Keep a committed operation in the ledger even when the user's goal is incomplete. Recheck authorization, revision, source version and instance generation before acting. Avoid automatic compensation.

Use [the draft contract](../android/transport-binder/src/main/kotlin/com/paos/transport/binder/AssistantDraftContract.kt) for foreground, user-initiated requests. Send a constrained action and an opaque object reference when needed. Both ends check the expected package and signer. The user edits and sends the draft. Resolve current data through authorized AAP tools. A draft grants no read, write or cloud permissions.

See [Alarm cross-app collaboration](ALARM_CROSS_APP_COLLABORATION.md) for independent approval, conditional no-op, status disclosure and source-version rules.
