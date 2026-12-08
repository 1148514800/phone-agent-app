# PAOS Calendar APP Specification (`v0.1.1`)

## 1. Overview & Security Boundary

**PAOS Calendar** (`PAOS 日历`) is an independent, offline-first Agent-native Android application (`android/apps/calendar`) enabling personal schedule management and three-APP collaboration alongside **PAOS Notes** and **PAOS Todo**.

| Attribute | Value |
| --- | --- |
| **Module** | `:android:apps:calendar` (`android/apps/calendar`) |
| **App Name** | `PAOS Calendar` (`en`) / `PAOS 日历` (`zh-CN`) |
| **Package / `applicationId`** | `com.paos.calendar` |
| **AAP `appId`** | `paos.calendar` |
| **Current Version** | `v0.1.1` (`versionCode = 2`; initial `v0.1.0`) |
| **Database** | Private Room SQLite (`paos_calendar.db`) |
| **Network / System Calendar Permissions** | **NONE** (Zero `INTERNET`, zero `READ_CALENDAR` / `WRITE_CALENDAR`, zero dangerous permissions — verified statically via `aapt2 dump permissions`) |
| **Binder Service** | `com.paos.calendar.agent.CalendarAgentService` (`com.paos.permission.BIND_AGENT_APP` + per-call UID/package/cert SHA-256 verification) |
| **Cross-APP Data Isolation** | Zero direct access to Notes, Todo, or Phone Agent databases |

Both the standalone Jetpack Compose UI (`MainActivity`) and the AAP v0.1 tool dispatcher (`CalendarToolsFactory`) share a single `CalendarRepository` and Room database.

---

## 2. Data Model & Strict Time / DST Semantics

### 2.1 Entities (`paos_calendar.db`)

- **`calendar_events`**:
  - `eventId` (PK, UUID), `title` (non-blank, `1..200` chars), `description` (`0..4000` chars, optional).
  - `startEpochMs` / `endEpochMs` (indexed UTC epoch milliseconds, strictly `startEpochMs < endEpochMs`, max duration 31 days).
  - `startAtIso` / `endAtIso` (ISO-8601 with explicit UTC offset formatted in `timeZone`, e.g. `2026-12-09T09:00:00+08:00`).
  - `timeZone` (validated IANA zone ID, e.g. `Asia/Shanghai`, `America/New_York`, `UTC`).
  - `createdAtEpochMs`, `createdAtIso`, `updatedAtEpochMs`, `updatedAtIso`, `revision` (starts at `1`, optimistic concurrency lock).
- **`calendar_idempotency_records`**:
  - Composite PK `(callerId, toolName, idempotencyKey)`, `requestHash`, `responseJson` (strictly non-private metadata receipt), `createdAtEpochMs`.

### 2.2 Time, DST & Half-Open Interval Rules (`CalendarTimeUtils`)

1. **Protocol Format**: All protocol timestamps require ISO-8601 with an explicit UTC offset (or `Z`); bare local datetimes without offsets are rejected with `INVALID_ARGUMENTS`. `timeZone` must be a valid IANA zone ID (raw numeric offsets like `+08:00` are rejected).
2. **DST Strictness (No Silent Guessing)**:
   - **Spring-forward gap** (e.g., `America/New_York` `2026-03-08 02:30`): explicitly rejected in both protocol parsing (`INVALID_ARGUMENTS`) and UI picker resolution (`CalendarDstException(GAP)`).
   - **Fall-back overlap** (e.g., `America/New_York` `2026-11-01 01:30`): local wall-clock UI picks without explicit offset are rejected (`CalendarDstException(OVERLAP)`), while protocol timestamps with explicit offsets (`-04:00` vs. `-05:00`) are accepted as distinct, unambiguous instants.
3. **Half-Open Intervals `[startAt, endAt)`**:
   - Overlap predicate: `startA < endB && startB < endA`.
   - Adjacent events (e.g. `09:00–10:00` and `10:00–11:00`) **do NOT conflict**.
   - Cross-midnight, cross-month, and cross-year events appear on every touched local date in both month-view dots and `calendar.list` range queries, while an event ending at exact `00:00:00` does **not** spill onto the next day.
4. **Query Bounds & Sorting**:
   - `calendar.list` requires `rangeStart < rangeEnd`, max range **93 days**, `limit` `1..50` (default `20`), `offset` `0..10000`, sorted deterministically by `startEpochMs ASC, endEpochMs ASC, eventId ASC`.

---

## 3. AAP v0.1 Tools & Privacy Classification

Permissions (default-DENY, isolated per `TrustedAppIdentity`): `calendar.read`, `calendar.write`.

| Tool | Permission | Side Effect | Idempotency | `outputDataClassification` | Key Behavior |
| --- | --- | --- | --- | --- | --- |
| `calendar.list` | `calendar.read` | `READ_ONLY` | None | `PRIVATE_CONTENT` | Queries overlapping events in `[rangeStart, rangeEnd)` (max 93 days) with deterministic sort & pagination (`items`, `totalCount`, `hasMore`, `nextOffset`). |
| `calendar.get` | `calendar.read` | `READ_ONLY` | None | `PRIVATE_CONTENT` | Returns full event fields (`eventId`, `title`, `description`, `startAt`, `endAt`, `timeZone`, `createdAt`, `updatedAt`, `revision`). |
| `calendar.create` | `calendar.write` | `WRITE` | Persistent (`caller_and_tool`) | `METADATA` | Creates single event (explicit 1-second precision). Checks conflicts transactionally; if `allowOverlap=false` (default) and conflicts exist, creates **zero** rows and returns AAP structured error `BUSINESS_REJECTED` (`-32009`) with privacy-safe conflict metadata (`reason="TIME_CONFLICT"`, `conflicts=[{eventId, startAt, endAt, timeZone}]`, zero private titles). |
| `calendar.update` | `calendar.write` | `WRITE` | Persistent (`caller_and_tool`) | `METADATA` | Optimistic lock via `expectedRevision`. Excludes self from overlap check and preserves exact stored timestamps when only `title`/`description` are edited. On stale revision or overlap (`allowOverlap=false`), mutates **zero** rows and returns AAP structured error `BUSINESS_REJECTED` (`-32009`) with `reason="REVISION_MISMATCH"` or `reason="TIME_CONFLICT"`. |

### 2.3 Timestamp Precision & Edit Preservation (`v0.1.1`)

- Calendar enforces **1-second precision** on newly created and time-modified events (`CalendarTimeUtils.normalizeToSecondPrecision`), explicitly rejecting sub-second-only intervals that would truncate to `startAt == endAt`.
- When updating only `title` or `description` (via UI or `calendar.update` without changing `startAt`/`endAt`), existing `startEpochMs` / `endEpochMs` values are preserved verbatim without unintended truncation.

### Transactional Conflict & Idempotency-First Guarantee

All writes execute inside `writeMutex.withLock { database.withTransaction { ... } }`:
1. **Idempotency lookup runs FIRST** (before revision and conflict checks): replaying an already-committed `idempotencyKey` with matching `canonicalArgsHash` always returns `replayed = true` with the original receipt, even if later events overlap or `revision` has incremented. Reusing a key with different arguments raises `IDEMPOTENCY_CONFLICT`.
2. **Never auto-destructive**: Conflicting events are never auto-deleted, moved, or overwritten.

---

## 4. Standalone UI & Day-1 Localization

- **Month View**: Year/Month header, previous/next month arrows, **Today / 今天** jump, Today & Selected Date highlights, event dot indicators on every spanned day (including cross-midnight events), selected-day sorted schedule cards, cross-day & foreign-timezone badges, and `+` FAB.
- **Native Pickers & Conflict UX**: Create/Edit dialog uses native Android `DatePickerDialog` and `TimePickerDialog` (no raw ISO-8601 manual entry required for users), inline validation/DST errors, and an explicit conflict warning banner with a separate **Allow Overlap & Save / 允许重叠并保存** action.
- **Day-1 i18n**: Reuses `:android:app-locale` (`AppCompatActivity` + `locales_config.xml` + `AppLocalesMetadataHolderService`) supporting **Follow System / 简体中文 / English** independently of Phone Agent, Notes, and Todo.

---

## 5. Out of Scope in `v0.1.0`

All-day events, recurring rules (RRULE), attendees/invites, locations/maps, attachments, system alarms/reminders, third-party calendar sync, and delete/batch-delete tools are intentionally excluded from `v0.1.0`.
