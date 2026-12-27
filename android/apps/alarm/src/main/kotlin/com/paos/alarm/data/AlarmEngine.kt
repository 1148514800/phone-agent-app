package com.paos.alarm.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Clock

/** Single process. All credential, Direct Boot and AlarmManager mutations share this gate. */
class AlarmEngine internal constructor(
    context: Context,
    internal val scheduler: Scheduler = AndroidSchedule(context),
    private val database: () -> AlarmDatabase
) {
    private val mirror = BootStore(context)
    private val lock = Mutex()
    private val queue = MutableStateFlow<List<RingEvent>>(emptyList())
    val ringing: StateFlow<List<RingEvent>> get() = queue
    private var checked = false
    private var lastBlock: String? = null
    private val dirty = mutableSetOf<String>()

    internal suspend fun <T> serialized(
        allowBootMirror: Boolean = false, block: Session.() -> T
    ): T = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                val db = if (scheduler.unlocked) try {
                    // Room opens lazily. Fail before entering the mutation, never retry a
                    // partially committed operation against an older copy of its inputs.
                    database().also { db ->
                        if (allowBootMirror && !db.isOpen) db.openHelper.writableDatabase
                    }
                } catch (failure: Exception) {
                    if (!allowBootMirror || failure is kotlinx.coroutines.CancellationException) throw failure
                    checked = false
                    return@withLock Session(null, storeUnavailable = true).block()
                } else null
                Session(db).block()
            } catch (failure: Exception) {
                if (failure !is AlarmFailure) checked = false
                throw failure
            }
        }
    }

    internal inner class Session(val db: AlarmDatabase?, val storeUnavailable: Boolean = false) {
        val dao = db?.alarms()
        val clock: Clock = scheduler.clock
        val boot = scheduler.boot

        fun current(id: String): AlarmRecord? {
            val plan = mirror.get(id)
            if (dao == null) return plan?.restore()
            val row = dao.get(id) ?: return null
            return if (plan != null && plan.revision == row.revision) plan.restore(row) else row
        }

        // Prevent Direct Boot from using a now-obsolete plan before changing the
        // credential store. Keep the actual system event until the Room commit.
        fun detach(row: AlarmRecord) = mirror.remove(row.id)
        fun restoreMirror(row: AlarmRecord) { if (row.spec.enabled) mirror.put(row) }

        fun invalidate(row: AlarmRecord) {
            clearTicket(row)
            mirror.remove(row.id)
            cancel(row)
            dirty.remove(row.id)
        }

        private fun cancel(row: AlarmRecord) {
            // A stale delivery is harmless: the receiver also checks the entire identity.
            runCatching { scheduler.cancel(row) }
        }

        private fun clearTicket(row: AlarmRecord) {
            val ticket = mirror.ticket(row.id) ?: return
            mirror.clearTicket(row.id)
            if (ticket.original.event != null && ticket.original.event != row.event) cancel(ticket.original.restore())
            if (ticket.proposed.event != row.event) cancel(ticket.proposed.restore())
        }

        private fun persist(row: AlarmRecord) {
            mirror.put(row)
            dao?.put(row)
            if (!row.spec.enabled && dao != null) mirror.remove(row.id)
        }

        private fun register(row: AlarmRecord): String? = try {
            scheduler.register(row)
            null
        } catch (_: SecurityException) {
            "EXACT_DENIED"
        } catch (_: RuntimeException) {
            "SCHEDULE_FAILED"
        }

        /** Durable intent -> system call -> acknowledgement. Notification revocation is not
         * exact alarm revocation. Keep previously confirmed alarms and their recurrences armed.
         * A new write with no visible controls stays explicitly unregistered. */
        fun schedule(
            row: AlarmRecord, previous: AlarmRecord? = null,
            blocked: String? = scheduler.blocked(), inSync: Boolean = false
        ): AlarmRecord {
            val unchanged = inSync && previous != null && blocked == null &&
                previous.state in registeredStates && previous == row.copy(state = previous.state)
            if (!unchanged) persist(row)
            if (previous != null && previous.event != row.event) cancel(previous)
            dirty.remove(row.id)
            if (row.event == null || row.nextAt == null) return row
            val warning = blocked?.takeIf { it in notificationIssues && previous?.state in registeredStates }
            val issue = if (blocked != null && warning == null) blocked else register(row)
            if (issue != null) {
                cancel(row)
                if (blocked == null || warning != null) dirty.add(row.id)
            }
            val status = when {
                row.active != null -> "RINGING"
                issue != null -> "ERROR"
                row.snoozeElapsed != null -> "SNOOZED"
                else -> "SCHEDULED"
            }
            // Android may revoke notification access between validation and registration.
            // Keep an accepted alarm armed, but never publish a clean success in that race.
            val observed = if (issue == null && !inSync) scheduler.blocked() else null
            if (observed == "EXACT_DENIED") {
                cancel(row)
                dirty.add(row.id)
                return row.copy(state = if (row.active != null) "RINGING" else "ERROR", issue = observed)
                    .also { persist(it) }
            }
            val confirmed = row.copy(state = status, issue = issue ?: observed ?: warning ?: row.issue)
            if (!unchanged || previous != confirmed) persist(confirmed)
            return confirmed
        }

        /** The previous player and the regular alarm stay live until the *new* registration
         * and the Room + Direct Boot acknowledgements have all succeeded. */
        fun snooze(row: AlarmRecord): Boolean {
            val target = AlarmTimes.finish(row, "SNOOZE", clock, scheduler.elapsed, boot)
            if (target.snoozeElapsed == null || scheduler.blocked() != null) return false
            try {
                mirror.stage(row, target)
                check(register(target) == null && scheduler.blocked() == null)
                val saved = target.copy(state = "SNOOZED")
                dao?.put(saved)
                mirror.put(saved)
                check(scheduler.blocked() == null)
                return true
            } catch (_: Exception) {
                // Returning false keeps the same active token, output and timeout in the UI/FGS.
                // If storage itself is unavailable, do not rely on another successful write.
                cancel(target)
                runCatching { mirror.clearTicket(row.id) }
                runCatching { mirror.put(row) }
                runCatching { dao?.put(row) }
                checked = false
                return false
            }
        }

        private fun pending(row: AlarmRecord, ticket: SnoozeTicket?): AlarmRecord {
            if (ticket == null || row.revision != ticket.original.revision) return row
            // A durable snooze request survived a process death. Only resume that revision
            // and token. A failure in a live session has priority over any stray ticket.
            if (row.active != null && row.active == ticket.original.active &&
                queue.value.none { it.token == row.active }
            ) return ticket.proposed.restore(row)
            return row
        }

        fun forDelivery(row: AlarmRecord, token: String): AlarmRecord {
            val ticket = mirror.ticket(row.id)
            val resolved = pending(row, ticket)
            if (ticket != null && ticket.original.revision == row.revision && resolved.snoozeElapsed != null &&
                ticket.original.event == token
            ) {
                // Even if the snooze delivery was skipped entirely, its next regular day survives.
                cancel(resolved)
                return ticket.original.restore(row).copy(active = null, state = "SCHEDULED")
            }
            return resolved
        }

        fun transition(row: AlarmRecord, old: AlarmRecord, blocked: String?) {
            if (row.snoozeElapsed == null) clearTicket(old)
            schedule(row, old, blocked)
        }

        private fun repair(stored: AlarmRecord, blocked: String?, inSync: Boolean) {
            val ticket = mirror.ticket(stored.id)
            val row = pending(stored, ticket)
            val live = queue.value.any { it.token == row.active }
            val desired = AlarmTimes.recover(row, clock, scheduler.elapsed, boot, live)
            if (ticket != null && ticket.original.revision == row.revision && desired.snoozeElapsed != null) {
                if (ticket.original.event != null && blocked != "EXACT_DENIED") {
                    val regular = ticket.original.restore(row).copy(active = null)
                    val next = AlarmTimes.recover(regular, clock, scheduler.elapsed, boot, false)
                    if (next.nextAt != null && next.nextAt <= checkNotNull(desired.nextAt)) {
                        clearTicket(row)
                        schedule(next, row, blocked)
                        return
                    }
                    if (next.event != null && register(next) == null && next.event != regular.event) {
                        mirror.stage(next, desired)
                        cancel(regular)
                    }
                }
            } else if (ticket != null) clearTicket(row)
            schedule(desired, row, blocked, inSync && stored == row)
        }

        fun reconcile(force: Boolean = true) {
            val blocked = scheduler.blocked()
            if (!force && checked && blocked == lastBlock) {
                // Recover transient OEM/security failures in-process, without repeated table scans.
                for (id in dirty.toList()) {
                    val row = current(id)
                    if (row == null) dirty.remove(id) else repair(row, blocked, false)
                }
                return
            }
            val plans = mirror.keys().toMutableSet()
            if (dao == null) {
                for (id in plans) mirror.get(id)?.restore()?.let { repair(it, blocked, true) }
            } else {
                for (row in dao.enabled()) {
                    plans.remove(row.id)
                    val shadow = mirror.get(row.id)?.takeIf { it.revision == row.revision }?.restore(row)
                    repair(shadow ?: row, blocked, shadow == row)
                }
                for (id in plans) {
                    mirror.get(id)?.restore()?.let { invalidate(it) } ?: mirror.remove(id)
                }
            }
            checked = dao != null
            lastBlock = blocked
        }

        fun ensureReady() {
            checkNotNull(dao)
            reconcile(false)
        }
    }

    suspend fun reconcile() = serialized { reconcile(true) }

    // Receivers can operate on the same minimal validated records as Direct Boot.
    // UI and AAP callers must still see credential storage failures.
    internal suspend fun restoreSystemPlans() = serialized(allowBootMirror = true) { reconcile(true) }

    internal suspend fun fire(
        id: String, revision: Long, token: String,
        receivedAt: Long = scheduler.clock.millis(), foregroundGranted: Boolean = true
    ): Boolean = serialized(allowBootMirror = true) {
        val stored = current(id) ?: return@serialized false
        if (revision != stored.revision) return@serialized false
        val resolved = forDelivery(stored, token)
        // A process may have died while playing yesterday's instance. Its persisted
        // active token must not consume today's independent system delivery.
        val old = if (resolved.active != null && queue.value.none { it.token == resolved.active })
            resolved.copy(active = null, lastOutcome = "MISSED") else resolved
        val eventRow = AlarmTimes.receive(old, token, clock, scheduler.elapsed, boot) ?: return@serialized false
        val blocked = scheduler.blocked()
        if (eventRow.active != token) {
            transition(eventRow, old, blocked)
            return@serialized false
        }
        val received = eventRow.copy(receivedAt = receivedAt)
        if (blocked == "EXACT_DENIED" || !foregroundGranted) {
            val missed = AlarmTimes.finish(received, "TIMEOUT", clock, scheduler.elapsed, boot)
            transition(missed.copy(issue = blocked ?: "SCHEDULE_FAILED"), old, blocked)
            return@serialized false
        }
        transition(received.copy(issue = blocked), old, blocked)
        val spec = received.spec
        val event = RingEvent(token, id, checkNotNull(received.triggerAt), receivedAt,
            spec.ringtone, spec.vibrate, spec.gradual, spec.snoozeMinutes, spec.label.takeIf { it.isNotEmpty() })
        queue.value = queue.value + event
        true
    }

    suspend fun finish(token: String, action: String): Boolean = serialized(allowBootMirror = true) {
        val event = queue.value.find { it.token == token } ?: return@serialized false
        if (action !in listOf("DISMISS", "SNOOZE", "TIMEOUT", "FAILED")) return@serialized false
        if (action == "SNOOZE") {
            if (queue.value.firstOrNull() != event) return@serialized false
            val confirmed = try {
                val row = current(event.alarmId)
                !storeUnavailable && row?.active == token && snooze(row)
            } catch (_: Exception) {
                checked = false
                false
            }
            if (!confirmed) {
                queue.value = queue.value.map { if (it.token == token) it.copy(snoozeFailed = true) else it }
                return@serialized false
            }
        } else {
            try {
                val row = current(event.alarmId)
                if (row?.active != token) return@serialized false
                val changed = AlarmTimes.finish(row, action, clock, scheduler.elapsed, boot)
                val outcome = if (action == "FAILED" && event.audioIssue != null)
                    changed.copy(lastOutcome = event.audioIssue) else changed
                transition(outcome, row, scheduler.blocked())
            } finally {
                queue.value = queue.value.filterNot { it.token == token }
            }
            return@serialized true
        }
        queue.value = queue.value.filterNot { it.token == token }
        true
    }

    suspend fun reportAudio(token: String, state: String, issue: String? = null, at: Long = scheduler.clock.millis()) = serialized(allowBootMirror = true) {
        val event = queue.value.firstOrNull()?.takeIf { it.token == token } ?: return@serialized
        queue.value = listOf(event.copy(audioState = state, audioIssue = issue)) + queue.value.drop(1)
        if (state !in listOf("PLAYING", "FALLBACK_PLAYING", "VIBRATION_ONLY")) return@serialized
        val row = current(event.alarmId) ?: return@serialized
        if (row.active != token) return@serialized
        val changed = if (state == "VIBRATION_ONLY") row.copy(lastOutcome = state)
            else row.copy(startedAt = row.startedAt ?: at, lastOutcome = null)
        if (row != changed) {
            mirror.put(changed)
            dao?.put(changed)
        }
    }

    suspend fun markStarted(token: String, at: Long = scheduler.clock.millis()) = reportAudio(token, "PLAYING", at = at)

    private companion object {
        val notificationIssues = setOf("NOTIFICATIONS_DISABLED", "CHANNEL_BLOCKED")
        val registeredStates = setOf("SCHEDULED", "SNOOZED", "RINGING")
    }
}
