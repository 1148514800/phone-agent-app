package com.paos.alarm.data

import com.paos.alarm.agent.AlarmStore
import kotlinx.coroutines.flow.Flow
import java.util.UUID

class AlarmRepository internal constructor(
    private val database: AlarmDatabase,
    private val engine: AlarmEngine
) : AlarmStore {
    private val alarms = database.alarms()

    // Read by the SDK on a Binder worker. Regenerates with the actual Room database.
    override val instanceGeneration by lazy {
        alarms.epoch() ?: run {
            alarms.ensureEpoch(Epoch())
            checkNotNull(alarms.epoch())
        }
    }

    fun observe(): Flow<List<AlarmRecord>> = alarms.observe()
    suspend fun reconcile() = engine.reconcile()

    override suspend fun get(id: String) = engine.serialized {
        ensureReady()
        current(id)
    }

    override suspend fun list(limit: Int, offset: Int) = engine.serialized {
        if (limit !in 1..128 || offset < 0) throw AlarmFailure("INVALID_ARGUMENT")
        ensureReady()
        alarms.list(limit, offset)
    }

    override suspend fun next() = engine.serialized {
        ensureReady()
        alarms.next(clock.millis())
    }

    private fun AlarmEngine.Session.findReceipt(request: WriteRequest): AlarmRecord? {
        val cached = alarms.receipt(request.key)?.replay(request) ?: return null
        if (cached.state != "PENDING") return cached
        // The original process died between the durable write and the final receipt.
        reconcile()
        val current = alarms.get(cached.id) ?: return cached
        if (current.revision != cached.revision) return cached
        return Receipt.of(request, current).also { alarms.record(it) }.replay(request)
    }

    override suspend fun replay(request: WriteRequest) = engine.serialized { findReceipt(request) }

    override suspend fun create(spec: AlarmSpec, request: WriteRequest?) =
        change(null, 0, request) { spec }

    override suspend fun update(id: String, revision: Long, spec: AlarmSpec, request: WriteRequest?) =
        change(id, revision, request) { spec }

    override suspend fun setEnabled(id: String, revision: Long, enabled: Boolean, request: WriteRequest?) =
        change(id, revision, request) { old -> checkNotNull(old).copy(enabled = enabled) }

    override suspend fun delete(id: String, revision: Long, request: WriteRequest?) =
        change(id, revision, request) { null }

    private suspend fun change(
        id: String?, revision: Long, request: WriteRequest?,
        edit: (AlarmSpec?) -> AlarmSpec?
    ): AlarmRecord = engine.serialized {
        if (request != null) findReceipt(request)?.let { return@serialized it }
        ensureReady()
        val old = id?.let { checkRevision(current(it), revision) }
        if (old == null && alarms.count() >= 128) throw AlarmFailure("LIMIT_REACHED")
        val proposed = edit(old?.spec)
        val now = clock.millis()
        val sameTime = old != null && proposed != null &&
            proposed.days == old.spec.days && proposed.date == old.spec.date &&
            proposed.hour == old.spec.hour && proposed.minute == old.spec.minute
        val keepSnooze = sameTime && old?.snoozeElapsed != null && proposed?.enabled == true
        val rule = when {
            proposed == null -> checkNotNull(old).spec.copy(enabled = false)
            keepSnooze -> AlarmTimes.normalize(proposed.copy(enabled = false), clock).copy(enabled = true)
            else -> AlarmTimes.normalize(proposed, clock)
        }
        val row = AlarmRecord(
            id ?: UUID.randomUUID().toString(), rule, revision + 1, old?.createdAt ?: now, now,
            null, "PENDING", lastDay = if (sameTime) old?.lastDay else null
        )
        val desired = if (keepSnooze) {
            val alarm = checkNotNull(old).copy(spec = rule, revision = row.revision, updatedAt = now, event = null)
            AlarmTimes.recover(alarm, clock, engine.scheduler.elapsed, boot, false)
        } else AlarmTimes.initial(row, clock)
        if (old != null) detach(old)
        // Keep the old system registration until the mutation and its receipt are durable.
        // A rollback must leave the previous alarm working, even before the next app launch.
        try {
            database.runInTransaction {
                if (proposed == null) alarms.remove(desired.id) else alarms.put(desired)
                if (request != null) {
                    alarms.record(Receipt.of(request, desired))
                    alarms.trimReceipts()
                }
            }
        } catch (failure: Exception) {
            if (old != null) runCatching { restoreMirror(old) }
            throw failure
        }
        if (old != null) invalidate(old)
        if (proposed == null || !desired.spec.enabled) return@serialized desired
        val saved = schedule(desired, old?.takeIf { it.registered })
        if (request != null) alarms.record(Receipt.of(request, saved))
        saved
    }
}
