# PAOS Todo APP (`android/apps/todo`)

`PAOS Todo` is the second independent Agent-native Android APP in the PAOS ecosystem, built in Phase 2 (`v0.3.0`) solely on `android/agent-sdk` and **AAP v0.1**—with **zero Todo-specific code in `AgentRuntime` or `PhoneGateway`**.

---

## 1. Application Identity & Isolation

| Property | Value |
|---|---|
| Module | `android/apps/todo` |
| Android `applicationId` | `com.paos.todo` |
| Version | `0.1.0` (`versionCode = 1`) |
| AAP `appId` | `paos.todo` |
| AAP `appName` | `PAOS Todo` |
| Private Room Database | `paos_todo.db` (zero access to `paos_notes.db`) |
| Binder Service | `com.paos.todo.agent.TodoAgentService` (`com.paos.permission.BIND_AGENT_APP`, action `com.paos.action.AAP_SERVICE`) |
| Manifest Permissions | **Zero `INTERNET`**, zero dangerous permissions, zero `QUERY_ALL_PACKAGES`, zero Root/Accessibility |

---

## 2. Room Database Schema (`paos_todo.db`)

### Table `todos`

| Column | Type | Constraints |
|---|---|---|
| `todoId` | TEXT | PRIMARY KEY (UUID) |
| `title` | TEXT | NOT NULL (1..200 chars, non-blank) |
| `description` | TEXT | NOT NULL (0..4000 chars, default `""`) |
| `status` | TEXT | NOT NULL (`pending` \| `completed`) |
| `priority` | TEXT | NOT NULL (`low` \| `normal` \| `high`) |
| `dueDate` | TEXT | Nullable strict calendar `YYYY-MM-DD` (local device date semantics) |
| `createdAtEpochMs` | INTEGER | NOT NULL |
| `createdAtIso` | TEXT | NOT NULL (ISO-8601 UTC) |
| `updatedAtIso` | TEXT | NOT NULL (ISO-8601 UTC) |
| `completedAtIso` | TEXT | Nullable ISO-8601 UTC |

### Table `idempotency_records`
Composite primary key `(callerId, toolName, idempotencyKey)` with `requestHash`, `responseJson`, and `createdAtEpochMs`—committed atomically inside the same `database.withTransaction` block as `todo.create` and `todo.complete`.

### Deterministic Query Ordering
All queries (both Compose UI `observeAll()` and `todo.list`) sort deterministically by:
1. `status`: `pending` before `completed`
2. `priority`: `high` > `normal` > `low`
3. `dueDate`: non-null ascending (nulls last)
4. `createdAtEpochMs` descending
5. `todoId` ascending tie-breaker

---

## 3. Exposed AAP v0.1 Tools (`TodoToolsFactory`)

| Tool Name | Required Permission | Side Effect | Idempotency | `outputDataClassification` | Output Fields |
|---|---|---|---|---|---|
| `todo.create` | `todo.write` | `WRITE` | `required=true` (`caller_and_tool`) | `metadata` | `todoId`, `status`, `priority`, `createdAt` (minimal receipt; no free-text echo) |
| `todo.list` | `todo.read` | `READ_ONLY` | `required=false` | **`private_content`** | `items[]` (`todoId`, `title`, `status`, `priority`, `dueDate`, `createdAt`, `completedAt`), `totalCount`, `pendingCount`, `completedCount`, `hasMore`, `nextOffset` |
| `todo.get` | `todo.read` | `READ_ONLY` | `required=false` | **`private_content`** | `todoId`, `title`, `description`, `status`, `priority`, `dueDate`, `createdAt`, `updatedAt`, `completedAt` |
| `todo.complete` | `todo.write` | `WRITE` | `required=true` (`caller_and_tool`) | `metadata` | `todoId`, `status`, `alreadyCompleted`, `completedAt` (minimal receipt; repeat call on completed item does not mutate `completedAt`) |

---

## 4. Standalone Compose UI (`com.paos.todo.ui.MainActivity`)

Designed with Material 3 matching `PAOS Notes` and fully usable without Phone Agent:
- **Summary Card**: Live Total / Pending / Completed counts.
- **Filter Chips**: `All`, `Pending`, `Completed`.
- **Todo List**: Title (strikethrough when completed), color-coded Priority badge (`HIGH`/`NORMAL`/`LOW`), optional `Due YYYY-MM-DD`, one-tap Complete button.
- **Create Dialog (`+` FAB)**: Title, optional Description, Priority chips, optional `YYYY-MM-DD` Due Date (strictly validated).
- **Detail Dialog**: Tap any task to view full description, timestamps, and Mark Completed action.
- Intentionally omitted in v0.1.0: project folders, recurring tasks, system alarms, subtasks, tags, cloud sync, delete.
