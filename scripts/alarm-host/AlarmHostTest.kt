package com.paos.alarm.data

import android.app.AlarmManager
import android.content.Context
import androidx.room.Room
import com.paos.alarm.AlarmApplication
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.system.measureNanoTime

/** Android framework shadows, real Room generated DAO + simulator, never counts as device delivery. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AlarmHostTest {
    private class Sim : Scheduler {
        override var unlocked = true
        override var clock: Clock = Clock.fixed(Instant.parse("2024-02-29T00:00:00Z"), ZoneOffset.UTC)
        override var elapsed = 0L
        override var boot = 1
        var deny: String? = null
        var reject = false
        var crash = false
        var beforeCrash = false
        var revoke: String? = null
        val registrations = mutableMapOf<String, Long>()
        override fun blocked() = deny
        override fun cancel(row: AlarmRecord) { registrations.remove(row.identity()) }
        override fun register(row: AlarmRecord) {
            if (beforeCrash) throw SimulatedCrash()
            if (reject) throw SecurityException()
            revoke?.let { deny = it }
            registrations[row.identity()] = row.nextAt!!
            if (crash) throw SimulatedCrash()
        }
        fun advance(row: AlarmRecord) {
            elapsed += row.nextAt!! - clock.millis()
            clock = Clock.fixed(Instant.ofEpochMilli(row.nextAt), ZoneOffset.UTC)
        }
    }
    private class SimulatedCrash : Error()
    private val app = RuntimeEnvironment.getApplication() as AlarmApplication
    private val db = Room.inMemoryDatabaseBuilder(app,AlarmDatabase::class.java).allowMainThreadQueries().build()
    private val sim = Sim()
    private fun fresh() = AlarmEngine(app,sim) { check(sim.unlocked); db }
    private val engine = fresh()
    private val repo = AlarmRepository(db,engine)
    private val rule = AlarmSpec(7,0,"private",days=31,ringtone="content://private")
    @After fun close() = db.close()

    @Test fun deniedForegroundNeverQueuesAudioAndPreservesTheNextDay() = runBlocking {
        val once = repo.create(rule.copy(days = 0))
        val repeat = repo.create(rule)
        sim.advance(once)
        for (row in listOf(once, repeat)) {
            assertFalse(engine.fire(row.id, row.revision, row.event!!, foregroundGranted = false))
            assertFalse(engine.fire(row.id, row.revision, row.event!!))
            val missed = checkNotNull(repo.get(row.id))
            assertNull(missed.active)
            assertNull(missed.startedAt)
            assertEquals("MISSED", missed.lastOutcome)
            assertEquals("SCHEDULE_FAILED", missed.issue)
        }
        assertTrue(engine.ringing.value.isEmpty())
        assertFalse(repo.get(once.id)!!.spec.enabled)
        val next = repo.get(repeat.id)!!
        assertEquals("SCHEDULED", next.state)
        assertEquals(next.nextAt, sim.registrations[next.identity()])
        assertNotEquals(repeat.event, next.event)
    }

    @Test fun sameWriteAndConcurrentEdit() = runBlocking {
        val request = WriteRequest("key","hash")
        val rows = List(6) { async(Dispatchers.Default) { repo.create(rule, request) } }.awaitAll()
        assertEquals(1,rows.map { it.id }.distinct().size)
        val receipt = db.alarms().receipt("key")!!
        assertFalse(receipt.snapshot.contains(rule.label))
        assertFalse(receipt.snapshot.contains("content://"))
        assertEquals(1,rows.count { !it.replayed })
        val one = rows.single { !it.replayed }
        val edits = List(3) { async { runCatching { repo.update(one.id,1,rule.copy(hour=8)) } } }.awaitAll()
        assertEquals(1,edits.count { it.isSuccess })
        assertEquals(2,edits.count { (it.exceptionOrNull() as? AlarmFailure)?.code == "REVISION_CONFLICT" })
        assertEquals("IDEMPOTENCY_CONFLICT", (runCatching {
            repo.create(rule,request.copy(hash="other"))
        }.exceptionOrNull() as AlarmFailure).code)
        assertFalse(engine.fire(one.id,one.revision,one.event!!))
        val off = repo.setEnabled(one.id,2,false)
        assertEquals("DISABLED",off.state)
        assertTrue(sim.registrations.isEmpty())
        val on = repo.setEnabled(one.id,3,true)
        val deletion = WriteRequest("delete","hash")
        repo.delete(on.id,4,deletion)
        assertTrue(repo.delete(on.id,4,deletion).replayed)
        assertFalse(engine.fire(on.id,on.revision,on.event!!))
        assertNull(repo.get(one.id))
    }

    @Test fun permissionsAndProcessDeath() = runBlocking {
        sim.deny = "NOTIFICATIONS_DISABLED"
        val row = repo.create(rule)
        assertEquals("ERROR",row.state)
        assertNull(repo.next())
        sim.deny = null
        sim.reject = true
        repo.reconcile()
        assertEquals("EXACT_DENIED",repo.get(row.id)?.issue)
        sim.reject = false
        assertEquals(row.id,repo.next()?.id)
        sim.registrations.clear()
        repo.reconcile()
        assertEquals(1,sim.registrations.size)
        sim.crash = true
        val request = WriteRequest("crash","hash")
        assertTrue(runCatching { repo.create(rule,request) }.exceptionOrNull() is SimulatedCrash)
        assertEquals(1,db.alarms().enabled().count { it.state == "PENDING" })
        sim.crash = false
        val recovered = AlarmRepository(db,fresh())
        recovered.reconcile()
        val retried = recovered.create(rule,request)
        assertTrue(retried.replayed)
        assertEquals("SCHEDULED",retried.state)
        assertEquals(2,sim.registrations.size)
        assertTrue(recovered.list(128,0).all { it.state == "SCHEDULED" })
    }

    @Test fun beforeFirstUnlockAndSnooze() = runBlocking {
        val row = repo.create(rule)
        sim.boot++
        sim.unlocked = false
        sim.registrations.clear()
        val locked = fresh()
        locked.reconcile()
        assertEquals(1,sim.registrations.size)
        sim.advance(row)
        assertTrue(locked.fire(row.id,1,row.event!!))
        assertFalse(locked.fire(row.id,1,row.event))
        assertNull(locked.ringing.value.single().label)
        assertNull(locked.ringing.value.single().ringtone)
        assertTrue(locked.finish(row.event,"SNOOZE"))
        assertFalse(locked.finish(row.event,"SNOOZE"))
        sim.unlocked = true
        locked.reconcile()
        val original = repo.get(row.id)!!
        assertEquals(rule,original.spec)
        val saved = repo.update(row.id,1,rule.copy(label = "new label"))
        assertEquals(original.nextAt,saved.nextAt)
        assertNotEquals(original.event,saved.event)
        assertEquals("SNOOZED",saved.state)
        sim.advance(saved)
        assertTrue(locked.fire(row.id,2,saved.event!!))
        locked.markStarted(saved.event)
        assertTrue(locked.finish(saved.event,"DISMISS"))
        assertNotNull(repo.get(row.id)!!.startedAt)
        assertTrue(repo.get(row.id)!!.nextAt!! > saved.nextAt!!)
    }

    @Test fun snoozeFailuresKeepTheLiveTokenAndRegularAlarm() = runBlocking {
        val rows = List(2) { repo.create(rule) }
        sim.advance(rows.first())
        for (row in rows) assertTrue(engine.fire(row.id, 1, row.event!!))
        val row = rows.first()
        val token = row.event!!
        val regular = sim.registrations.toMap()
        suspend fun failsSafely() {
            assertFalse(engine.finish(token, "SNOOZE"))
            assertTrue(engine.ringing.value.first().snoozeFailed)
            assertEquals(listOf(token, rows.last().event), engine.ringing.value.map { it.token })
            assertEquals(token, db.alarms().get(row.id)?.active)
            assertEquals(regular, sim.registrations)
        }
        sim.reject = true
        failsSafely()
        sim.reject = false
        for (issue in listOf("NOTIFICATIONS_DISABLED", "CHANNEL_BLOCKED", "EXACT_DENIED")) {
            sim.deny = issue
            failsSafely()
            sim.deny = null
            sim.revoke = issue
            failsSafely()
            sim.deny = null
            sim.revoke = null
        }
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER deny_snooze BEFORE UPDATE ON alarms WHEN NEW.state='SNOOZED' BEGIN SELECT RAISE(ABORT,'fault'); END"
        )
        failsSafely()
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER deny_snooze")
        assertTrue(engine.finish(token, "DISMISS"))
        assertFalse(engine.finish(token, "SNOOZE"))
        assertEquals(rows.last().event,engine.ringing.value.single().token)
        assertEquals(regular, sim.registrations)
    }

    @Test fun recoverSnoozeAcrossBothRegistrationCrashWindows() = runBlocking {
        for (before in listOf(true, false)) {
            val isolated = fresh()
            val store = AlarmRepository(db,isolated)
            val row = store.create(rule)
            sim.advance(row)
            assertTrue(isolated.fire(row.id, 1, row.event!!))
            val regular = db.alarms().get(row.id)!!
            sim.beforeCrash = before
            sim.crash = true
            assertTrue(runCatching { isolated.finish(row.event, "SNOOZE") }.exceptionOrNull() is SimulatedCrash)
            sim.beforeCrash = false
            sim.crash = false
            val recovered = fresh()
            val after = AlarmRepository(db,recovered)
            after.reconcile()
            val deferred = after.get(row.id)!!
            assertEquals("SNOOZED",deferred.state)
            assertEquals(regular.nextAt, sim.registrations[regular.identity()])
            assertTrue(deferred.registered)
            assertEquals(2, sim.registrations.size)
            sim.advance(deferred)
            assertTrue(recovered.fire(row.id, 1, deferred.event!!))
            assertFalse(recovered.fire(row.id, 1, deferred.event))
            assertTrue(recovered.finish(deferred.event, "DISMISS"))
            assertEquals(regular.nextAt,after.get(row.id)?.nextAt)
            after.delete(row.id,1)
            assertTrue(sim.registrations.isEmpty())
        }
    }

    @Test fun notificationRevocationDoesNotCancelAnExistingAlarm() = runBlocking {
        val row = repo.create(rule)
        sim.deny = "NOTIFICATIONS_DISABLED"
        assertEquals(row.id, repo.next()?.id)
        assertEquals(sim.deny, repo.get(row.id)?.issue)
        assertTrue(repo.get(row.id)!!.registered)
        assertFalse(repo.create(rule).registered)
        assertEquals(1,sim.registrations.size)
        sim.advance(row)
        assertTrue(engine.fire(row.id,1,row.event!!))
        assertTrue(engine.finish(row.event,"DISMISS"))
        assertTrue(repo.get(row.id)!!.registered)
        sim.deny = null
        assertNull(repo.get(row.id)?.issue)
        assertEquals(2,sim.registrations.size)
    }

    @Test fun declinedEditRetainsPreviousDeliveryEvenBeforeUnlock() = runBlocking {
        val row = repo.create(rule)
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER deny_edit BEFORE UPDATE ON alarms WHEN NEW.revision = 2 BEGIN SELECT RAISE(ABORT,'fault'); END"
        )
        assertTrue(runCatching { repo.update(row.id,1,rule.copy(hour=9)) }.isFailure)
        assertEquals(row.nextAt,sim.registrations[row.identity()])
        sim.unlocked = false
        sim.advance(row)
        val locked = fresh()
        assertTrue(locked.fire(row.id,1,row.event!!))
        assertNull(locked.ringing.value.single().label)
    }

    @Test fun databaseOpenFailureOnUnlockKeepsDismissAvailable() = runBlocking {
        val row = repo.create(rule.copy(days = 0))
        sim.unlocked = false
        val locked = AlarmEngine(app,sim) { error("storage unavailable") }
        sim.advance(row)
        assertTrue(locked.fire(row.id,1,row.event!!))
        sim.unlocked = true
        assertFalse(locked.finish(row.event,"SNOOZE"))
        assertTrue(locked.ringing.value.single().snoozeFailed)
        assertTrue(locked.finish(row.event,"DISMISS"))
        repo.reconcile()
        assertEquals("COMPLETED",repo.get(row.id)?.state)
    }

    @Test fun coldDeliveryDuringCredentialOutageUsesOnlyTheVerifiedMirror() = runBlocking {
        val row = repo.create(rule.copy(days = 0))
        val cold = AlarmEngine(app, sim) { error("locked credential store") }
        sim.registrations.clear()
        cold.restoreSystemPlans()
        assertEquals(row.nextAt, sim.registrations[row.identity()])
        sim.advance(row)
        assertFalse(cold.fire(row.id, 2, row.event!!))
        assertFalse(cold.fire(row.id, 1, "wrong"))
        assertTrue(cold.fire(row.id, 1, row.event))
        assertFalse(cold.fire(row.id, 1, row.event))
        assertNull(cold.ringing.value.single().label)
        assertNull(cold.ringing.value.single().ringtone)
        cold.markStarted(row.event)
        assertFalse(cold.finish(row.event, "SNOOZE"))
        assertTrue(cold.finish(row.event, "DISMISS"))
        repo.reconcile()
        val merged = checkNotNull(repo.get(row.id))
        assertEquals("COMPLETED", merged.state)
        assertFalse(merged.spec.enabled)
        assertEquals(row.spec, merged.spec.copy(enabled = true))
        assertEquals(row.nextAt, merged.startedAt)
    }

    @Test fun permissionChangesDuringRegistrationAreInTheReceipt() = runBlocking {
        sim.revoke = "CHANNEL_BLOCKED"
        val accepted = repo.create(rule)
        assertTrue(accepted.registered)
        assertEquals("CHANNEL_BLOCKED", accepted.issue)
        assertEquals(accepted.nextAt, sim.registrations[accepted.identity()])
        sim.revoke = null
        sim.deny = null
        repo.reconcile()
        assertNull(repo.get(accepted.id)?.issue)
        sim.revoke = "EXACT_DENIED"
        val denied = repo.create(rule.copy(hour = 8))
        assertEquals("ERROR", denied.state)
        assertFalse(denied.registered)
        assertNull(sim.registrations[denied.identity()])
        sim.revoke = null
        sim.deny = null
        assertTrue(repo.get(denied.id)!!.registered)
    }

    @Test fun stalePlayerAfterProcessDeathCannotSwallowTomorrow() = runBlocking {
        val row = repo.create(rule)
        sim.advance(row)
        assertTrue(engine.fire(row.id,1,row.event!!))
        val tomorrow = db.alarms().get(row.id)!!
        sim.advance(tomorrow)
        val cold = fresh()
        assertTrue(cold.fire(row.id,1,tomorrow.event!!))
        assertFalse(cold.finish(row.event,"DISMISS"))
        cold.reportAudio(tomorrow.event, "FAILED", "FOCUS_DENIED")
        assertTrue(cold.finish(tomorrow.event,"FAILED"))
        val after = db.alarms().get(row.id)!!
        assertEquals("FOCUS_DENIED",after.lastOutcome)
        assertTrue(after.registered)
        assertNull(after.startedAt)
    }

    @Test fun multipleAlarmsAndStaleDismissal() = runBlocking {
        val rows = List(2) { repo.create(rule.copy(days=0)) }
        sim.advance(rows.first())
        rows.forEach { assertTrue(engine.fire(it.id,1,it.event!!)) }
        assertEquals(2,engine.ringing.value.size)
        assertEquals("RINGING",(runCatching { repo.delete(rows[0].id,1) }.exceptionOrNull() as AlarmFailure).code)
        assertTrue(engine.finish(rows[0].event!!,"DISMISS"))
        assertFalse(engine.finish(rows[0].event!!,"DISMISS"))
        assertEquals(rows[1].event,engine.ringing.value.single().token)
        assertTrue(engine.finish(rows[1].event!!,"TIMEOUT"))
        assertEquals("MISSED",repo.get(rows[1].id)?.state)
        assertTrue(sim.registrations.isEmpty())
    }

    @Test fun rebootWhileLockedAndZoneChangeRejectOldPlanAndMergeOnce() = runBlocking {
        val original = repo.create(rule.copy(days = 0))
        sim.registrations.clear()
        sim.boot++
        sim.unlocked = false
        sim.clock = sim.clock.withZone(java.time.ZoneId.of("America/New_York"))
        val locked = fresh()
        locked.restoreSystemPlans()
        val shifted = BootStore(app).get(original.id)!!.restore()
        val due = Instant.parse("2024-02-29T12:00:00Z")
        assertEquals(due.toEpochMilli(), shifted.nextAt)
        assertEquals(mapOf(shifted.identity() to shifted.nextAt), sim.registrations)
        assertNotEquals(original.event, shifted.event)
        sim.clock = Clock.fixed(Instant.ofEpochMilli(original.nextAt!!), sim.clock.zone)
        assertFalse(locked.fire(original.id, 1, original.event!!))
        sim.clock = Clock.fixed(due, sim.clock.zone)
        val token = checkNotNull(shifted.event)
        assertTrue(locked.fire(original.id, 1, token))
        assertNull(locked.ringing.value.single().label)
        assertNull(locked.ringing.value.single().ringtone)
        locked.reportAudio(token, "FALLBACK_PLAYING")
        assertTrue(locked.finish(token, "DISMISS"))
        sim.unlocked = true
        val restored = AlarmRepository(db, fresh())
        restored.reconcile()
        val row = checkNotNull(restored.get(original.id))
        assertEquals(original.spec.copy(enabled = false), row.spec)
        assertEquals("COMPLETED", row.state)
        assertEquals(shifted.nextAt, row.startedAt)
        restored.reconcile()
        assertEquals(row, restored.get(original.id))
        assertFalse(fresh().fire(original.id, 1, token))
        assertTrue(sim.registrations.isEmpty())
    }

    @Test fun coldQueueIgnoresOutOfTurnAudioAndDistinguishesVibration() = runBlocking {
        val first = repo.create(rule.copy(days = 0))
        val second = repo.create(rule.copy(days = 0))
        sim.advance(first)
        val cold = fresh()
        val a = checkNotNull(first.event)
        val b = checkNotNull(second.event)
        assertTrue(cold.fire(first.id, 1, a))
        assertTrue(cold.fire(second.id, 1, b))
        cold.reportAudio(b, "PLAYING")
        assertNull(db.alarms().get(second.id)?.startedAt)
        cold.reportAudio(a, "VIBRATION_ONLY")
        assertTrue(cold.finish(a, "DISMISS"))
        cold.reportAudio(a, "PLAYING")
        val ended = checkNotNull(db.alarms().get(first.id))
        assertEquals("COMPLETED", ended.state)
        assertEquals("VIBRATION_ONLY", ended.lastOutcome)
        assertNull(ended.startedAt)
        assertNull(db.alarms().get(second.id)?.startedAt)
        cold.reportAudio(b, "PLAYING")
        assertTrue(cold.finish(b, "DISMISS"))
        assertEquals(second.nextAt, db.alarms().get(second.id)?.startedAt)
        assertFalse(cold.finish(a, "DISMISS"))
        assertTrue(cold.ringing.value.isEmpty())
    }

    @Test fun alarmClockShadowRegistersAndCancels() = runBlocking {
        val manager = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val row = app.repository.create(rule)
        assertEquals("SCHEDULED",row.state)
        assertEquals(row.nextAt,manager.nextAlarmClock?.triggerTime)
        app.repository.delete(row.id,row.revision)
        assertNull(manager.nextAlarmClock)
    }

    @Test fun boundedCost() = runBlocking {
        val write = List(32) { i -> measureNanoTime { repo.create(rule.copy(minute=i)) } }.sorted()
        val check = List(11) { measureNanoTime { repo.reconcile() } }.sorted()
        val next = List(101) { measureNanoTime { repo.next() } }.sorted()
        println("Sim + Room (us) 32 writes p50/p95 " + write[16]/1000 + "/" + write[30]/1000 +
            ", 32-row reconcile median " + check[5]/1000 + ", next p50/p95 " + next[50]/1000 + "/" + next[95]/1000)
        assertEquals(32,sim.registrations.size)
    }
}
