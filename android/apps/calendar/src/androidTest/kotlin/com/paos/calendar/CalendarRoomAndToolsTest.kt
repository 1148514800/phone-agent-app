package com.paos.calendar

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.calendar.agent.CalendarToolsFactory
import com.paos.calendar.data.CalendarDatabase
import com.paos.calendar.data.CalendarRepository
import com.paos.calendar.data.ManualWriteOutcome
import com.paos.protocol.AapClient
import com.paos.protocol.AapErrorType
import com.paos.protocol.CallerContext
import com.paos.protocol.DataClassification
import com.paos.protocol.InMemoryAapTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import java.time.LocalDate
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.ZoneId

/**
 * Instrumented Room + AAP v0.1 contract tests for PAOS Calendar:
 * - Tool descriptors & strict privacy classifications (METADATA writes vs PRIVATE_CONTENT reads)
 * - CRUD, deterministic sorting, pagination, cross-midnight/month/year queries
 * - Half-open adjacent non-conflict vs overlapping conflict detection
 * - Explicit allowOverlap without deleting/moving existing events
 * - Optimistic revision locking (`expectedRevision` mismatch)
 * - Idempotency-first replay even AFTER later overlapping events or revision increments
 * - Concurrent write transaction serialization (zero race double-booking)
 */
@RunWith(AndroidJUnit4::class)
class CalendarRoomAndToolsTest {

    private lateinit var db: CalendarDatabase
    private lateinit var repo: CalendarRepository

    @Test
    fun dayAndMonthViewsUseLocalMidnightsAcrossDaylightSaving() = runBlocking {
        val zone = ZoneId.of("America/New_York")
        val date = LocalDate.of(2026, 3, 8)
        val start = date.atStartOfDay(zone).toInstant()
        val end = date.plusDays(1).atStartOfDay(zone).toInstant()
        repo.createEventManual("Before", startInstant = start.minusSeconds(3600), endInstant = start, zoneId = zone)
        repo.createEventManual("Today", startInstant = start, endInstant = end, zoneId = zone)
        repo.createEventManual("After", startInstant = end, endInstant = end.plusSeconds(3600), zoneId = zone)
        assertEquals(3, repo.observeCount().first())
        assertEquals(listOf("Today"), repo.observeDay(date, zone).first().map { it.title })
        assertEquals(setOf(date), repo.observeMarkedDates(date, date, zone).first())
    }

    @Test
    fun longestOverlappingEventStillMarksTheLastVisibleDay() = runBlocking {
        val zone = ZoneId.of("Asia/Shanghai")
        val day = LocalDate.of(2026, 5, 2)
        val end = day.atStartOfDay(zone).toInstant().plusSeconds(1)
        val start = end.minusSeconds(31L * 86400)
        repo.createEventManual("Long", startInstant = start, endInstant = end, zoneId = zone)
        assertEquals("Long", repo.observeDay(day, zone).first().single().title)
        assertEquals(setOf(day), repo.observeMarkedDates(day, day, zone).first())
        assertTrue(repo.observeDay(day.plusDays(1), zone).first().isEmpty())
    }

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = CalendarDatabase.createInMemory(ctx)
        repo = CalendarRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun toolsListPrivacyClassificationsCrudConflictAndPaginationWorkEndToEnd() = runBlocking {
        val dispatcher = CalendarToolsFactory.createDispatcher(repo)
        val client = AapClient(InMemoryAapTransport(dispatcher))
        val fullCaller = CallerContext("android:pkg=com.paos.phoneagent", setOf("calendar.read", "calendar.write"))
        val readOnlyCaller = CallerContext("android:pkg=com.paos.phoneagent", setOf("calendar.read"))

        // 1. Verify tools/list metadata & DataClassification
        val toolsEnv = client.listTools(fullCaller, expectedAppId = "paos.calendar")
        assertTrue(toolsEnv.isSuccess)
        val tools = client.decodeToolsList(toolsEnv).tools.associateBy { it.name }
        assertEquals(setOf("calendar.list", "calendar.get", "calendar.create", "calendar.update", "calendar.delete"), tools.keys)
        assertEquals(listOf("calendar.delete"), tools.getValue("calendar.delete").requiredPermissions)
        assertEquals(DataClassification.PRIVATE_CONTENT, tools["calendar.list"]!!.outputDataClassification)
        assertEquals(DataClassification.PRIVATE_CONTENT, tools["calendar.get"]!!.outputDataClassification)
        assertEquals(DataClassification.METADATA, tools["calendar.create"]!!.outputDataClassification)
        assertEquals(DataClassification.METADATA, tools["calendar.update"]!!.outputDataClassification)

        // 2. Unauthorized write rejected
        val unauth = client.callTool(
            readOnlyCaller,
            "calendar.create",
            buildJsonObject {
                put("title", "Unauthorized")
                put("startAt", "2026-12-09T09:00:00+08:00")
                put("endAt", "2026-12-09T10:00:00+08:00")
                put("timeZone", "Asia/Shanghai")
            },
            idempotencyKey = "cal-unauth-1"
        )
        assertFalse(unauth.isSuccess)
        assertEquals(AapErrorType.PERMISSION_DENIED.name, unauth.error?.data?.errorType)

        // 3. Create event #1 [09:00, 10:00)
        val create1Args = buildJsonObject {
            put("title", "Architecture Sync")
            put("description", "Discuss Phase 3.3")
            put("startAt", "2026-12-09T09:00:00+08:00")
            put("endAt", "2026-12-09T10:00:00+08:00")
            put("timeZone", "Asia/Shanghai")
        }
        val create1 = client.callTool(fullCaller, "calendar.create", create1Args, idempotencyKey = "cal-create-1")
        assertTrue(create1.isSuccess)
        val out1 = create1.result!!["output"]!!.jsonObject
        assertTrue(out1["created"]!!.jsonPrimitive.boolean)
        assertFalse(out1["conflict"]!!.jsonPrimitive.boolean)
        assertEquals(1L, out1["revision"]!!.jsonPrimitive.long)
        assertFalse("METADATA receipt must NOT echo title", out1.containsKey("title"))
        assertFalse("METADATA receipt must NOT echo description", out1.containsKey("description"))
        val event1Id = out1["eventId"]!!.jsonPrimitive.content

        // 4. Adjacent event #2 [10:00, 11:00) MUST NOT conflict!
        val createAdj = client.callTool(
            fullCaller,
            "calendar.create",
            buildJsonObject {
                put("title", "Design Review")
                put("startAt", "2026-12-09T10:00:00+08:00")
                put("endAt", "2026-12-09T11:00:00+08:00")
                put("timeZone", "Asia/Shanghai")
            },
            idempotencyKey = "cal-create-adj"
        )
        assertTrue(createAdj.isSuccess)
        val outAdj = createAdj.result!!["output"]!!.jsonObject
        assertTrue("Adjacent [10:00,11:00) must succeed without conflict", outAdj["created"]!!.jsonPrimitive.boolean)
        assertFalse(outAdj["conflict"]!!.jsonPrimitive.boolean)

        // 5. Overlapping event [09:30, 10:30) with allowOverlap=false -> explicit BUSINESS_REJECTED (confirmed zero write)!
        val createConflict = client.callTool(
            fullCaller,
            "calendar.create",
            buildJsonObject {
                put("title", "Conflicting Call")
                put("startAt", "2026-12-09T09:30:00+08:00")
                put("endAt", "2026-12-09T10:30:00+08:00")
                put("timeZone", "Asia/Shanghai")
            },
            idempotencyKey = "cal-create-conflict"
        )
        assertFalse("Conflict with allowOverlap=false must return BUSINESS_REJECTED error", createConflict.isSuccess)
        assertEquals(AapErrorType.BUSINESS_REJECTED.name, createConflict.error?.data?.errorType)
        val confDetails = createConflict.error?.data?.details!!
        assertEquals("TIME_CONFLICT", confDetails["reason"]!!.jsonPrimitive.content)
        assertFalse(confDetails["writeCommitted"]!!.jsonPrimitive.boolean)
        val conflictsArr = confDetails["conflicts"]!!.jsonArray
        assertEquals(2, conflictsArr.size)
        // Verify conflict entries contain ZERO private titles
        assertFalse(conflictsArr[0].jsonObject.containsKey("title"))

        // 6. Explicit allowOverlap=true succeeds WITHOUT deleting or modifying existing events
        val createAllowedOverlap = client.callTool(
            fullCaller,
            "calendar.create",
            buildJsonObject {
                put("title", "Urgent Overlap Call")
                put("startAt", "2026-12-09T09:30:00+08:00")
                put("endAt", "2026-12-09T10:30:00+08:00")
                put("timeZone", "Asia/Shanghai")
                put("allowOverlap", true)
            },
            idempotencyKey = "cal-create-overlap-ok"
        )
        assertTrue(createAllowedOverlap.isSuccess)
        val outOverlap = createAllowedOverlap.result!!["output"]!!.jsonObject
        assertTrue(outOverlap["created"]!!.jsonPrimitive.boolean)
        assertTrue(outOverlap["conflict"]!!.jsonPrimitive.boolean)

        // 7. CRITICAL: Replay original `cal-create-1` AFTER overlapping event was added -> MUST replay cleanly!
        val replay1 = client.callTool(fullCaller, "calendar.create", create1Args, idempotencyKey = "cal-create-1")
        assertTrue(replay1.isSuccess)
        assertTrue("Replay must set replayed=true", replay1.result!!["replayed"]!!.jsonPrimitive.boolean)
        assertEquals(event1Id, replay1.result!!["output"]!!.jsonObject["eventId"]!!.jsonPrimitive.content)

        // 8. Different args with reused idempotencyKey -> IDEMPOTENCY_CONFLICT
        val keyConflict = client.callTool(
            fullCaller,
            "calendar.create",
            buildJsonObject {
                put("title", "Different Title")
                put("startAt", "2026-12-09T14:00:00+08:00")
                put("endAt", "2026-12-09T15:00:00+08:00")
                put("timeZone", "Asia/Shanghai")
            },
            idempotencyKey = "cal-create-1"
        )
        assertFalse(keyConflict.isSuccess)
        assertEquals(AapErrorType.IDEMPOTENCY_CONFLICT.name, keyConflict.error?.data?.errorType)

        // 9. calendar.get & calendar.list pagination & deterministic sorting
        val get1 = client.callTool(fullCaller, "calendar.get", buildJsonObject { put("eventId", event1Id) })
        assertTrue(get1.isSuccess)
        assertEquals("Architecture Sync", get1.result!!["output"]!!.jsonObject["title"]!!.jsonPrimitive.content)

        val page1 = client.callTool(
            fullCaller,
            "calendar.list",
            buildJsonObject {
                put("rangeStart", "2026-12-09T00:00:00+08:00")
                put("rangeEnd", "2026-12-10T00:00:00+08:00")
                put("limit", 2)
                put("offset", 0)
            }
        )
        assertTrue(page1.isSuccess)
        val p1Out = page1.result!!["output"]!!.jsonObject
        assertEquals(3, p1Out["totalCount"]!!.jsonPrimitive.int)
        assertTrue(p1Out["hasMore"]!!.jsonPrimitive.boolean)
        assertEquals(2, p1Out["nextOffset"]!!.jsonPrimitive.int)
        assertEquals(2, p1Out["items"]!!.jsonArray.size)
        // Sorted by startAt ASC: 09:00 first, 09:30 second
        assertEquals("Architecture Sync", p1Out["items"]!!.jsonArray[0].jsonObject["title"]!!.jsonPrimitive.content)
        assertEquals("Urgent Overlap Call", p1Out["items"]!!.jsonArray[1].jsonObject["title"]!!.jsonPrimitive.content)
    }

    @Test
    fun updateOptimisticRevisionSelfExclusionIdempotentReplayAndCrossMidnightWork() = runBlocking {
        val dispatcher = CalendarToolsFactory.createDispatcher(repo)
        val client = AapClient(InMemoryAapTransport(dispatcher))
        val caller = CallerContext("android:pkg=com.paos.phoneagent", setOf("calendar.read", "calendar.write"))

        // Create cross-midnight & cross-year event: 2026-12-31 23:00 -> 2027-01-01 01:00
        val created = client.callTool(
            caller,
            "calendar.create",
            buildJsonObject {
                put("title", "New Year Release Watch")
                put("startAt", "2026-12-31T23:00:00+08:00")
                put("endAt", "2027-01-01T01:00:00+08:00")
                put("timeZone", "Asia/Shanghai")
            },
            idempotencyKey = "cal-ny-1"
        )
        assertTrue(created.isSuccess)
        val eventId = created.result!!["output"]!!.jsonObject["eventId"]!!.jsonPrimitive.content

        // Must appear in BOTH Dec 31 and Jan 1 range queries!
        val dec31 = client.callTool(
            caller,
            "calendar.list",
            buildJsonObject {
                put("rangeStart", "2026-12-31T00:00:00+08:00")
                put("rangeEnd", "2027-01-01T00:00:00+08:00")
            }
        )
        assertEquals(1, dec31.result!!["output"]!!.jsonObject["totalCount"]!!.jsonPrimitive.int)

        val jan1 = client.callTool(
            caller,
            "calendar.list",
            buildJsonObject {
                put("rangeStart", "2027-01-01T00:00:00+08:00")
                put("rangeEnd", "2027-01-02T00:00:00+08:00")
            }
        )
        assertEquals(1, jan1.result!!["output"]!!.jsonObject["totalCount"]!!.jsonPrimitive.int)

        // Self-exclusion on update: extending endAt to 01:30 MUST NOT conflict with itself!
        val updateArgs = buildJsonObject {
            put("eventId", eventId)
            put("expectedRevision", 1)
            put("title", "New Year Release Watch (Extended)")
            put("endAt", "2027-01-01T01:30:00+08:00")
        }
        val upd1 = client.callTool(caller, "calendar.update", updateArgs, idempotencyKey = "cal-upd-1")
        assertTrue(upd1.isSuccess)
        val upd1Out = upd1.result!!["output"]!!.jsonObject
        assertTrue(upd1Out["updated"]!!.jsonPrimitive.boolean)
        assertFalse(upd1Out["conflict"]!!.jsonPrimitive.boolean)
        assertFalse(upd1Out["revisionMismatch"]!!.jsonPrimitive.boolean)
        assertEquals(2L, upd1Out["revision"]!!.jsonPrimitive.long)

        // CRITICAL: Replay `cal-upd-1` with expectedRevision=1 AFTER revision became 2 -> MUST replay cleanly!
        val upd1Replay = client.callTool(caller, "calendar.update", updateArgs, idempotencyKey = "cal-upd-1")
        assertTrue(upd1Replay.isSuccess)
        assertTrue(upd1Replay.result!!["replayed"]!!.jsonPrimitive.boolean)
        assertEquals(2L, upd1Replay.result!!["output"]!!.jsonObject["revision"]!!.jsonPrimitive.long)

        // NEW update with stale expectedRevision=1 -> MUST reject with BUSINESS_REJECTED (REVISION_MISMATCH)!
        val staleUpd = client.callTool(
            caller,
            "calendar.update",
            buildJsonObject {
                put("eventId", eventId)
                put("expectedRevision", 1)
                put("title", "Stale Overwrite Attempt")
            },
            idempotencyKey = "cal-upd-stale"
        )
        assertFalse("Stale expectedRevision must return BUSINESS_REJECTED error", staleUpd.isSuccess)
        assertEquals(AapErrorType.BUSINESS_REJECTED.name, staleUpd.error?.data?.errorType)
        val staleDetails = staleUpd.error?.data?.details!!
        assertEquals("REVISION_MISMATCH", staleDetails["reason"]!!.jsonPrimitive.content)
        assertFalse(staleDetails["writeCommitted"]!!.jsonPrimitive.boolean)
        assertEquals(2L, staleDetails["currentRevision"]!!.jsonPrimitive.long)

        // Verify stored title was NOT overwritten
        assertEquals("New Year Release Watch (Extended)", repo.getEvent(eventId)!!.title)
    }

    @Test
    fun titleOnlyEditPreservesExactOriginalStartAndEndTimestampsIncludingLegacyPrecision() = runBlocking {
        // Insert a legacy row with non-zero seconds & milliseconds directly into Room to verify Section 8.2 compatibility
        val legacyStartMs = Instant.parse("2026-12-18T01:05:37.450Z").toEpochMilli()
        val legacyEndMs = Instant.parse("2026-12-18T02:05:37.450Z").toEpochMilli()
        db.eventDao().insert(
            com.paos.calendar.data.CalendarEventEntity(
                eventId = "legacy-prec-1",
                title = "Legacy Precision Event",
                description = "Old desc",
                startEpochMs = legacyStartMs,
                endEpochMs = legacyEndMs,
                startAtIso = "2026-12-18T09:05:37+08:00",
                endAtIso = "2026-12-18T10:05:37+08:00",
                timeZone = "Asia/Shanghai",
                createdAtEpochMs = legacyStartMs,
                createdAtIso = "2026-12-18T01:05:37Z",
                updatedAtEpochMs = legacyStartMs,
                updatedAtIso = "2026-12-18T01:05:37Z",
                revision = 1L
            )
        )

        val dispatcher = CalendarToolsFactory.createDispatcher(repo)
        val client = AapClient(InMemoryAapTransport(dispatcher))
        val caller = CallerContext("android:pkg=com.paos.phoneagent", setOf("calendar.read", "calendar.write"))

        // Update ONLY title & description via AAP tool -> startEpochMs & endEpochMs MUST NOT drift!
        val upd = client.callTool(
            caller,
            "calendar.update",
            buildJsonObject {
                put("eventId", "legacy-prec-1")
                put("expectedRevision", 1)
                put("title", "Legacy Precision Event (Renamed)")
                put("description", "Updated desc only")
            },
            idempotencyKey = "cal-prec-upd-1"
        )
        assertTrue(upd.isSuccess)
        val after = repo.getEvent("legacy-prec-1")!!
        assertEquals("Legacy Precision Event (Renamed)", after.title)
        assertEquals(legacyStartMs, after.startEpochMs)
        assertEquals(legacyEndMs, after.endEpochMs)
        assertEquals(2L, after.revision)
    }

    @Test
    fun concurrentConflictingCreatesSerializeTransactionallySoOnlyOneSucceeds() = runBlocking {
        val zone = ZoneId.of("Asia/Shanghai")
        val start = Instant.parse("2026-12-15T01:00:00Z")
        val end = Instant.parse("2026-12-15T02:00:00Z")

        val results = (1..6).map { i ->
            async(Dispatchers.IO) {
                repo.createEventManual(
                    title = "Concurrent Slot $i",
                    description = "",
                    startInstant = start,
                    endInstant = end,
                    zoneId = zone,
                    allowOverlap = false
                )
            }
        }.awaitAll()

        val savedCount = results.count { it is ManualWriteOutcome.Saved }
        val conflictCount = results.count { it is ManualWriteOutcome.ConflictDetected }
        assertEquals("Exactly 1 concurrent non-overlapping create must succeed", 1, savedCount)
        assertEquals("Remaining 5 concurrent creates must cleanly detect conflict", 5, conflictCount)

        val page = repo.listEvents("2026-12-15T00:00:00+08:00", "2026-12-16T00:00:00+08:00")
        assertEquals(1, page.totalCount)
        assertNotNull(page.items.first().eventId)
    }
}
