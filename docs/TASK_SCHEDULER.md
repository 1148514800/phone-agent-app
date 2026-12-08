# PAOS Android Task Scheduler & DST Semantics (`v0.4.5`)

PAOS Phase 3.5 implements background scheduling on Android using **AndroidX WorkManager** (`work-runtime-ktx`), a deterministic pure-JVM `ScheduleCalculator`, Room-backed atomic occurrence claiming, and reboot/clock-change reconciliation — without requesting exact alarms, battery-optimization exemptions, or permanent background services.

---

## 1. Scheduling Architecture

| Component | Responsibility |
| --- | --- |
| `ScheduleCalculator` | Computes the next wall-clock trigger instant in the task's pinned IANA timezone with injectable `Clock` for deterministic testing. |
| `ScheduleRepository` (`paos_proactive.db`) | Encrypted Room storage for `ScheduledTaskEntity` and `ScheduledTaskRunEntity`, enforcing `@PrimaryKey occurrenceId` atomic claiming and crash-startup `RUNNING -> INTERRUPTED` recovery. |
| `TaskScheduler` | Schedules ONE unique `OneTimeWorkRequest` (`ExistingWorkPolicy.REPLACE`, name `paos_proactive_task_<taskId>`) calculated for the next target timestamp, plus a 6-hour periodic `TaskRecoveryWorker`. |
| `ScheduledTaskWorker` | Thin `CoroutineWorker` carrying **only non-sensitive IDs** (`taskId`, `taskRevision`, `occurrenceId`, `scheduledAtMs`) in WorkManager `Data` — zero prompts, titles, API keys, or outputs. |
| `TaskRescheduleReceiver` | Listens for `BOOT_COMPLETED`, `TIME_SET`, `TIMEZONE_CHANGED`, and `MY_PACKAGE_REPLACED` (`RECEIVE_BOOT_COMPLETED`) to reconcile active schedules cleanly. |

---

## 2. Explicit Timezone & DST Rules (`ScheduleCalculator`)

DAILY and WEEKLY tasks are **never** scheduled using naive fixed 24-hour intervals. Every next occurrence is computed from the wall-clock `(localDate, localTime)` in the task's validated IANA `ZoneId` (raw numeric offsets like `+08:00` are rejected):

1. **Spring-Forward DST Gap (Non-Existent Local Time)**:
   - Example: `America/New_York` `2026-03-08 02:30` (`zone.rules.getValidOffsets(ldt).isEmpty()`).
   - Behavior: Explicitly **skipped** (never silently shifted forward or backward), recorded as a `SKIPPED` occurrence with `errorCode = "DST_NON_EXISTENT_LOCAL_TIME"`, and the next trigger advances cleanly to the next valid scheduled day (`2026-03-09 02:30`).
2. **Fall-Back DST Overlap (Ambiguous Local Time)**:
   - Example: `America/New_York` `2026-11-01 01:30` occurs twice (`-04:00` EDT and `-05:00` EST).
   - Behavior: Deterministically resolves ONLY the **earlier offset** (`validOffsets.first()` -> `-04:00`), guaranteeing **at most one execution** on overlap days. Once that trigger fires, the next scheduled trigger advances to `2026-11-02 01:30`.
3. **Cross-Day, Cross-Week & ONCE Schedules**:
   - `ONCE`: executes at the single resolved `(onceDateIso, localTime, timeZone)` instant and then sets `enabled = false`, `nextRunAtEpochMs = null`.
   - `DAILY`: advances to today's target wall-clock time if strictly in the future, otherwise tomorrow's target wall-clock time.
   - `WEEKLY`: finds the next ISO day-of-week (`1..7`, Mon–Sun) strictly in the future in the task's pinned IANA timezone.

---

## 3. Reliability, Idempotency & Crash Recovery

- **Stable `occurrenceId` & Atomic Claiming**:
  - Scheduled occurrences use deterministic ID `"occ:${taskId}:r${revision}:${scheduledAtEpochMs}"`.
  - `ScheduleRepository.tryClaimRunAtomically(...)` executes `INSERT OR IGNORE` inside a Room `@Transaction` against `@PrimaryKey occurrenceId`.
  - Duplicate WorkManager callbacks immediately receive `false` and exit with **zero** duplicate model requests and **zero** duplicate notifications.
- **Stale Revision & Disabled/Deleted Worker Invalidation**:
  - Before claiming an occurrence, `ProactiveTaskEngine` loads the live `ScheduledTask` from Room. If the task was deleted, disabled, or `liveTask.revision != expectedRevision`, the old Worker exits immediately with zero side effects.
- **Process Crash Recovery (No Auto-Replay of Uncertain Runs)**:
  - On application startup, `markInterruptedRunsOnStartup()` transitions any persisted `RUNNING` row to `INTERRUPTED` (`errorCode = "PROCESS_INTERRUPTED"`). Because a crashed process cannot confirm whether a cloud model request was already dispatched, PAOS does **not** auto-restart interrupted runs.
- **Missed Execution Window (No Batch Catch-Up)**:
  - Default execution window is **6 hours** (`DEFAULT_MISSED_WINDOW_MS = 6h`).
  - If `now - scheduledAt > 6h` (e.g., device was powered off or in prolonged Doze), the occurrence is recorded once as `MISSED` (`errorCode = "MISSED_EXECUTION_WINDOW"`) and `nextRunAt` advances strictly to the next future slot `> now`. Historical missed occurrences are never batch-replayed.
- **Zero Infinite Retries & Least Privilege**:
  - `ScheduledTaskWorker` always returns `Result.success()` after persisting terminal status (`COMPLETED`, `PARTIAL`, `FAILED`, `CANCELLED`, `MISSED`, `SKIPPED`, `NEEDS_AUTHORIZATION`) — never returning `Result.retry()` on network errors.
  - Verified statically via `aapt2 dump permissions`: Phone Agent requests **zero** `SCHEDULE_EXACT_ALARM`, **zero** `USE_EXACT_ALARM`, and **zero** `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` permissions. Exact second/minute firing is explicitly not guaranteed under Android Doze/OEM battery policies.
