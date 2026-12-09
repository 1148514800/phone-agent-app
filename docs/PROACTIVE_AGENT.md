# PAOS Proactive Agent & Scheduled Tasks Architecture (`v0.4.5`)

Phase 3.5 enables user-configured proactive scheduled tasks in **PAOS Phone Agent (`v0.4.5`)** so the Agent can periodically inspect authorized personal data, generate structured summaries or reminders, and notify the user without waiting for a manual chat prompt — while strictly enforcing read-only background safety, independent authorization, unified execution coordination, and zero-leak privacy.

---

## 1. Architecture Overview (Single Shared Agent Loop)

PAOS does **not** introduce a second Agent Loop. All proactive tasks reuse the exact same production components:

- **`RunCoordinator`**: Single process-wide execution coordinator shared by Manual Chat (`AgentSessionController`), Proactive AI Tasks, and Proactive Local Rule Tasks (`ProactiveTaskEngine`). Guarantees at most **one** Agent-class execution at any time; manual chat has priority and can cancel an active background task immediately.
- **Single Shared `AgentRuntime` + `AgentRunExecutionPolicy`**: Proactive AI tasks invoke the exact same `AgentRuntime.executeRun(...)` instance with a strict code-enforced `AgentRunExecutionPolicy` (`readOnlyOnly = true`, `allowRemoteDevices = false`, `allowInteractivePrompts = false`, exact pinned `allowedToolBindings`, tightened turn/tool/duration caps, live revocation recheck, and task-scoped cloud egress gate).
- **`SecureToolExecutor` -> `PhoneGateway` -> Binder IPC**: Both Local Rule and AI tasks read real data from `PAOS Notes`, `PAOS Todo`, and `PAOS Calendar` exclusively through `SecureToolExecutor` and `PhoneGateway` — never opening other APPs' SQLite databases directly.
- **Encrypted Local Persistence (`paos_proactive.db`)**: Dedicated Room database (`scheduled_tasks`, `scheduled_task_runs`) encrypted via `AndroidKeyStore` AES-256-GCM (`AndroidKeystoreChatCipher`, distinct per-record AADs for task titles, instructions, and run summaries).

---

## 2. Two Proactive Task Types

### 2.1 Local Rule Tasks (`ProactiveTaskType.RULE` — Zero Cloud Model Calls)
Implemented deterministically in `LocalRuleTaskExecutor`:
- `UPCOMING_TODOS`: queries `todo.list(status="pending")` via Binder IPC and filters upcoming (within 48 hours) or high-priority items.
- `OVERDUE_TODOS`: queries `todo.list(status="pending")` and lists items with `dueDate < today` in the task's pinned IANA timezone.
- `TODAY_SCHEDULE`: queries `calendar.list` for today's `[00:00, +1d 00:00)` window in the task's timezone.
- `DAILY_TASK_STATS`: deterministically computes completed, pending, overdue todo counts and (if authorized) today's calendar event count.

Local rule tasks make **zero** cloud LLM HTTP requests and work 100% offline.

### 2.2 AI Analysis Tasks (`ProactiveTaskType.AI` — Strictly Read-Only)
Reuses the shared `AgentRuntime` with `AgentRunExecutionPolicy`:
- Built-in templates: **Daily Morning Briefing**, **Daily Summary**, **Weekly Plan** (plus **Todo Due Reminder** as a local rule template), as well as custom user instructions.
- **Code-enforced prohibition** (never relies on system prompts):
  - `SideEffect.WRITE` and `SideEffect.DESTRUCTIVE` tools are filtered out before model tool registration AND blocked in code (`DENIED_BACKGROUND_WRITE` / `DENIED_UNREGISTERED`) if the model attempts them.
  - Remote Mac / cross-device tools (`transportKind != "binder"`) are blocked in code.
  - Permission management, scheduling management, and interactive approval/egress popups are prohibited (`allowInteractivePrompts = false`).
- If zero authorized read tools actually succeed during an AI run, the run is **never** marked `COMPLETED` (marked `FAILED` or `PARTIAL`).

---

## 3. Independent Proactive Task Authorization (`ScheduledTaskPolicy`)

Granting foreground chat read access to an APP **never** implicitly authorizes unattended background execution or background cloud uploads.

Before enabling any task, the **Authorize Scheduled Task** review screen explicitly presents:
1. Task title, instruction, schedule frequency, local time, and pinned IANA timezone.
2. Exact local Binder `READ_ONLY` tools bound to full `TrustedAppIdentity` (`grantScopeKey`) and live `toolDefinitionHash`.
3. Whether a cloud model is used, the pinned `providerName` + `providerFingerprint`, and exact cloud data scopes (`APP_SUMMARY`, `PRIVATE_CONTENT`). `SENSITIVE` data is **permanently prohibited** from background cloud tasks.
4. Notification privacy mode (`TITLE_ONLY`: title + generic completion status only).

### Live Re-Validation & Revocation
- **Substantive edit invalidation**: editing task type, rule kind, instruction, schedule frequency/time/timezone, allowed tools, data scopes, or model provider increments `revision` and invalidates prior authorization until the user explicitly re-confirms.
- **Pre-run, mid-run, and pre-notification rechecks**: authorization is re-verified before execution, before every model turn, before every tool dispatch, before every cloud upload, and right before delivering a notification.
- **Revocation behavior**: revoking an APP permission, changing the model provider, disabling/deleting the task, or toggling **Global Pause** immediately cancels any affected in-flight background task, suppresses notification delivery (`SUPPRESSED_BY_POLICY`), and marks missing authorization as `NEEDS_AUTHORIZATION`.
- **Honest cloud boundary**: data already transmitted to an external cloud model cannot be recalled.

---

## 4. Concurrency, Foreground Isolation & Default Budgets

| Control | Default Limit / Behavior |
| --- | --- |
| Enabled tasks cap | Maximum **10** enabled proactive tasks (`MAX_ENABLED_TASKS = 10`) |
| Single run timeout | Maximum **120 seconds** (`DEFAULT_MAX_DURATION_SEC = 120`) |
| AI model turn cap | Maximum **4** model turns (`DEFAULT_MAX_MODEL_TURNS = 4`, clamped to `AgentRunLimits`) |
| Tool call cap | Maximum **10** tool calls (`DEFAULT_MAX_TOOL_CALLS = 10`, clamped to `AgentRunLimits`) |
| Concurrent execution | At most **1** active Agent-class run via `RunCoordinator`; manual chat has priority and can cancel an active background task |
| Foreground chat isolation | Background runs execute with `priorMessages = emptyList()`, never modify chat messages, never overwrite the composer draft, and never inject background results into chat model context |
| Global pause | Persisted toggle (`ProactiveSettingsStore`) immediately cancels active background runs and blocks new triggers |

---

## 5. Privacy-Safe Notifications (`TaskNotificationManager`)

- Android 13+ (`API >= 33`) explicitly checks `POST_NOTIFICATIONS`; if denied, the encrypted result is still saved locally inside PAOS and recorded with `NotificationDeliveryStatus.PERMISSION_DENIED`.
- Notification content uses `VISIBILITY_PRIVATE` and displays **only** the task title and a generic status message — never exposing private notes, todo titles, calendar contents, or AI summary text on the lock screen.
- Uses deterministic notification IDs derived from `occurrenceId` (`stableNotificationId`) to prevent duplicate alerts.
- Tapping a notification deep-links directly into the **Tasks** tab and opens that specific run detail (`ACTION_OPEN_PROACTIVE_RUN`).
- Zero full-screen intents and zero notification action buttons that trigger background writes.

---

## 6. Phase 3.6 (`v0.4.6`) Scheduling Hardening & Personalized Task Memories

- **Scheduling & History Hardening**:
  - `ProactiveDao.upsertTask` uses Room `@Upsert` (never `@Insert(REPLACE)`), preserving all historical `scheduled_task_runs` and `occurrenceId` dedup records across task edits.
  - `TOO_EARLY` triggers reschedule and return `null` with zero execution; atomic claiming validates `revision`, `enabled`, `nextRunAtEpochMs`, execution window, and `globalPaused` transactionally; conditional SQL updates prevent stale workers from overwriting concurrent edits or re-enabling paused tasks.
  - `TaskScheduler` tags work with `paos_occ_<occurrenceId>` so `reconcileAllSchedules` preserves active `ENQUEUED`/`RUNNING` instances; startup crash recovery isolates pre-startup `RUNNING` rows (`startedAtEpochMs < processStartEpochMs`) from newly claimed active runs; `NonCancellable` blocks guarantee terminal persistence, schedule advancement, and `RunCoordinator` lease release.
  - `LocalRuleTaskExecutor` paginates bounded reads (`offset`/`hasMore`) and reports `PARTIAL` (`DATA_TRUNCATED_PARTIAL`) whenever results are truncated; AI tasks default `allowCloudPrivate = false`; system notifications are delivered strictly **after** `completeRun` persists the run outcome (`retryNotificationDelivery` never re-runs the Agent).
- **Optional Task-Bound Personal Memories**:
  - AI scheduled tasks may optionally select specific active memories from `paos_memory.db` (default OFF). Grants bind strictly to `(taskId, taskRevision, memoryId, memoryRevision, providerFingerprint)` and **never** inherit foreground chat memory grants.
  - Background tasks cannot create, modify, or delete memories, and memory content never loosens `readOnlyOnly = true` or `allowRemoteDevices = false`.
  - `ProactiveDatabase.MIGRATION_1_2` adds `memoryProvenanceCsv` to `scheduled_task_runs` so revoking/deleting/updating a memory immediately cancels affected runs and redacts derived summaries. Local rule tasks remain 0 HTTP calls.
