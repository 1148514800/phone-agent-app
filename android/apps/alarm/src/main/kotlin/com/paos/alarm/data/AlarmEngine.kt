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

    internal suspend fun <T> serialized(block: Session.() -> T): T = withContext(Dispatchers.IO) {
        lock.withLock { Session(if (scheduler.unlocked) database() else null).block() }
    }

    internal inner class Session(val db: AlarmDatabase?) {
        val dao = db?.alarms()
        val clock: Clock = scheduler.clock
        val boot = scheduler.boot

        fun current(id: String): AlarmRecord? {
            val plan = mirror.get(id)
            if (dao == null) return plan?.restore()
            val row = dao.get(id) ?: return null
            return if (plan != null && plan.revision == row.revision) plan.restore(row) else row
        }

        // Invalidate before changing configuration. A crash before the Room commit will
        // restore the old intent on reconciliation. A committed change wins by revision.
        fun invalidate(row: AlarmRecord) {
            mirror.remove(row.id)
            cancel(row)
        }

        private fun cancel(row: AlarmRecord) {
            // A stale delivery is harmless: the receiver also checks the entire identity.
            runCatching { scheduler.cancel(row) }
        }

        private fun persist(row: AlarmRecord) {
            mirror.put(row)
            dao?.put(row)
            if (!row.spec.enabled && dao != null) mirror.remove(row.id)
        }

        /** Durable intent -> system call -> acknowledgement. A PENDING delivery is valid
         * if Android fired it after registration but before the acknowledgement was stored. */
        fun schedule(
            row: AlarmRecord, previous: AlarmRecord? = null,
            blocked: String? = scheduler.blocked(), inSync: Boolean = false
        ): AlarmRecord {
            val unchanged = inSync && previous != null && blocked == null &&
                previous.state in listOf("SCHEDULED", "SNOOZED", "RINGING") &&
                previous == row.copy(state = previous.state)
            if (!unchanged) persist(row)
            if (previous != null && previous.event != row.event) cancel(previous)
            if (row.event == null || row.nextAt == null) return row

            val issue = blocked ?: try {
                scheduler.register(row)
                null
            } catch (_: SecurityException) {
                "EXACT_DENIED"
            } catch (_: RuntimeException) {
                "SCHEDULE_FAILED"
            }
            if (issue != null) cancel(row)
            val status = when {
                row.active != null -> "RINGING"
                issue != null -> "ERROR"
                row.snoozeElapsed != null -> "SNOOZED"
                else -> "SCHEDULED"
            }
            val confirmed = row.copy(state = status, issue = issue ?: row.issue)
            if (!unchanged || previous != confirmed) persist(confirmed)
            return confirmed
        }

        fun reconcile(force: Boolean = true) {
            val blocked = scheduler.blocked()
            // Lifecycle re-entry, boot, clock changes and grants are explicit repair points.
            // Repeated IPC reads only recheck system access, never rescan on each read.
            if (!force && checked && blocked == lastBlock) return
            val plans = mirror.keys().toMutableSet()
            val active = queue.value.mapTo(hashSetOf()) { it.token }
            fun repair(row: AlarmRecord, inSync: Boolean) {
                val desired = AlarmTimes.recover(row, clock, scheduler.elapsed, boot, row.active in active)
                schedule(desired, row, blocked, inSync)
            }
            if (dao == null) {
                for (id in plans) mirror.get(id)?.restore()?.let { repair(it, true) }
            } else {
                for (row in dao.enabled()) {
                    plans.remove(row.id)
                    val shadow = mirror.get(row.id)?.takeIf { it.revision == row.revision }?.restore(row)
                    repair(shadow ?: row, shadow == row)
                }
                for (id in plans) {
                    mirror.get(id)?.restore()?.let { cancel(it) }
                    mirror.remove(id)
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

    internal suspend fun fire(id: String, revision: Long, token: String, receivedAt: Long = scheduler.clock.millis()): Boolean = serialized {
        val old = current(id) ?: return@serialized false
        if (revision != old.revision || old.event != token) return@serialized false
        val transition = AlarmTimes.receive(old, token, clock, scheduler.elapsed, boot) ?: return@serialized false
        val blocked = scheduler.blocked()
        if (transition.active != token) {
            schedule(transition, old, blocked)
            return@serialized false
        }
        val received = transition.copy(receivedAt = receivedAt)
        if (blocked != null) {
            val missed = AlarmTimes.finish(received, "TIMEOUT", clock, scheduler.elapsed, boot)
            schedule(missed.copy(issue = blocked), old, blocked)
            return@serialized false
        }
        schedule(received, old, null)
        val spec = received.spec
        val event = RingEvent(token, id, checkNotNull(received.triggerAt), checkNotNull(received.receivedAt),
            spec.ringtone, spec.vibrate, spec.gradual, spec.snoozeMinutes, spec.label.takeIf { it.isNotEmpty() })
        queue.value = queue.value + event
        true
    }

    suspend fun finish(token: String, action: String): Boolean = serialized {
        val event = queue.value.find { it.token == token } ?: return@serialized false
        if (action !in listOf("DISMISS", "SNOOZE", "TIMEOUT", "FAILED")) return@serialized false
        val row = current(event.alarmId)
        try {
            if (row?.active != token) return@serialized false
            val changed = AlarmTimes.finish(row, action, clock, scheduler.elapsed, boot)
            schedule(changed, row)
            true
        } finally {
            queue.value = queue.value.filterNot { it.token == token }
        }
    }

    suspend fun markStarted(token: String, at: Long = scheduler.clock.millis()) = serialized {
        val event = queue.value.firstOrNull { it.token == token } ?: return@serialized
        val row = current(event.alarmId) ?: return@serialized
        if (row.active == token && row.startedAt == null) {
            val started = row.copy(startedAt = at)
            mirror.put(started)
            dao?.put(started)
        }
    }
}
