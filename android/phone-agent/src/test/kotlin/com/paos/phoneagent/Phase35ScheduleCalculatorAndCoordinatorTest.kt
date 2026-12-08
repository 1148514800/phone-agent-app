package com.paos.phoneagent

import com.paos.phoneagent.proactive.AuthorizedToolBinding
import com.paos.phoneagent.proactive.CoordinatedRunKind
import com.paos.phoneagent.proactive.ProactiveTaskType
import com.paos.phoneagent.proactive.RunAcquireResult
import com.paos.phoneagent.proactive.RunCoordinator
import com.paos.phoneagent.proactive.ScheduleCalculator
import com.paos.phoneagent.proactive.ScheduleRepository
import com.paos.phoneagent.proactive.ScheduleType
import com.paos.phoneagent.proactive.ScheduledTask
import com.paos.phoneagent.proactive.TaskAuthorizationConfig
import com.paos.phoneagent.proactive.TriggerWindowEvaluation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Pure-JVM deterministic tests for Phase 3.5 Sections 6, 7 & 8:
 * - ScheduleCalculator (ONCE, DAILY, WEEKLY, strict IANA TZ, DST spring-forward gap skip,
 *   DST fall-back overlap single earlier-offset fire, missed-window detection).
 * - Substantive edit re-authorization detection.
 * - RunCoordinator mutual exclusion & manual chat priority cancellation.
 */
class Phase35ScheduleCalculatorAndCoordinatorTest {

    @Test
    fun `rejects non-IANA numeric offsets and calculates ONCE DAILY WEEKLY triggers accurately`() {
        val calc = ScheduleCalculator()
        assertTrue(runCatching { calc.validateIanaZone("+08:00") }.isFailure)
        assertTrue(runCatching { calc.validateIanaZone("Invalid/Zone") }.isFailure)

        val zone = ZoneId.of("Asia/Shanghai")
        // 2026-12-08 (Tuesday) 07:30+08:00
        val now = ZonedDateTime.of(2026, 12, 8, 7, 30, 0, 0, zone).toInstant().toEpochMilli()

        // DAILY 08:00 -> same day 08:00
        val dailySameDay = calc.computeNextTrigger(ScheduleType.DAILY, "08:00", "Asia/Shanghai", afterEpochMs = now)
        assertEquals(
            ZonedDateTime.of(2026, 12, 8, 8, 0, 0, 0, zone).toInstant().toEpochMilli(),
            dailySameDay.nextTriggerAtEpochMs
        )

        // DAILY 07:00 -> next day 07:00
        val dailyNextDay = calc.computeNextTrigger(ScheduleType.DAILY, "07:00", "Asia/Shanghai", afterEpochMs = now)
        assertEquals(
            ZonedDateTime.of(2026, 12, 9, 7, 0, 0, 0, zone).toInstant().toEpochMilli(),
            dailyNextDay.nextTriggerAtEpochMs
        )

        // WEEKLY Sunday (7) 20:00 -> 2026-12-13 20:00
        val weeklySun = calc.computeNextTrigger(
            ScheduleType.WEEKLY,
            "20:00",
            "Asia/Shanghai",
            daysOfWeek = setOf(7),
            afterEpochMs = now
        )
        assertEquals(
            ZonedDateTime.of(2026, 12, 13, 20, 0, 0, 0, zone).toInstant().toEpochMilli(),
            weeklySun.nextTriggerAtEpochMs
        )

        // ONCE in past -> null
        val oncePast = calc.computeNextTrigger(
            ScheduleType.ONCE,
            "07:00",
            "Asia/Shanghai",
            onceDateIso = "2026-12-08",
            afterEpochMs = now
        )
        assertNull(oncePast.nextTriggerAtEpochMs)
    }

    @Test
    fun `handles DST spring-forward gap by explicitly skipping and fall-back overlap with single earlier offset`() {
        val ny = ZoneId.of("America/New_York")
        val calc = ScheduleCalculator()

        // 1. Spring-forward gap: 2026-03-08 02:30 does NOT exist in America/New_York!
        val beforeGap = ZonedDateTime.of(2026, 3, 8, 1, 0, 0, 0, ny).toInstant().toEpochMilli()
        val gapRes = calc.computeNextTrigger(ScheduleType.DAILY, "02:30", "America/New_York", afterEpochMs = beforeGap)
        assertEquals(1, gapRes.skippedDstOccurrences.size)
        assertEquals(ScheduleCalculator.DST_GAP_REASON, gapRes.skippedDstOccurrences.first().reason)
        assertEquals(
            ZonedDateTime.of(2026, 3, 9, 2, 30, 0, 0, ny).toInstant().toEpochMilli(),
            gapRes.nextTriggerAtEpochMs
        )

        // 2. Fall-back overlap: 2026-11-01 01:30 occurs TWICE (-04:00 EDT and -05:00 EST).
        // Must pick ONLY the earlier offset (-04:00), and subsequent trigger advances to 2026-11-02 01:30!
        val beforeOverlap = ZonedDateTime.of(2026, 11, 1, 0, 30, 0, 0, ny).toInstant().toEpochMilli()
        val firstOverlap = calc.computeNextTrigger(ScheduleType.DAILY, "01:30", "America/New_York", afterEpochMs = beforeOverlap)
        val expectedEarlier = ZonedDateTime.ofStrict(
            java.time.LocalDateTime.of(2026, 11, 1, 1, 30),
            java.time.ZoneOffset.ofHours(-4),
            ny
        ).toInstant().toEpochMilli()
        assertEquals(expectedEarlier, firstOverlap.nextTriggerAtEpochMs)
        assertTrue(firstOverlap.skippedDstOccurrences.isEmpty())

        // After the earlier overlap fires, next trigger MUST advance to Nov 2 (NOT fire a second time on Nov 1!)
        val afterFirstFire = expectedEarlier + 1_000L
        val nextAfterOverlap = calc.computeNextTrigger(ScheduleType.DAILY, "01:30", "America/New_York", afterEpochMs = afterFirstFire)
        assertEquals(
            ZonedDateTime.of(2026, 11, 2, 1, 30, 0, 0, ny).toInstant().toEpochMilli(),
            nextAfterOverlap.nextTriggerAtEpochMs
        )
    }

    @Test
    fun `evaluates missed execution window and substantive edit reauthorization rules`() {
        val base = Instant.parse("2026-12-08T08:00:00Z").toEpochMilli()
        val calc = ScheduleCalculator(
            clock = Clock.fixed(Instant.ofEpochMilli(base + 7 * 3600_000L), ZoneId.of("UTC")),
            missedWindowMs = 6 * 3600_000L
        )
        assertEquals(TriggerWindowEvaluation.MISSED_WINDOW, calc.evaluateWindow(base))
        assertEquals(TriggerWindowEvaluation.READY_TO_RUN, calc.evaluateWindow(base + 6 * 3600_000L))
        assertEquals(TriggerWindowEvaluation.TOO_EARLY, calc.evaluateWindow(base + 8 * 3600_000L))

        val orig = ScheduledTask(
            taskId = "t-1",
            title = "Morning",
            taskType = ProactiveTaskType.AI,
            instruction = "Briefing",
            scheduleType = ScheduleType.DAILY,
            localTime = "08:00",
            timeZone = "Asia/Shanghai",
            enabled = true,
            revision = 1,
            nextRunAtEpochMs = base,
            lastRunAtEpochMs = null,
            lastRunStatus = null,
            createdAtEpochMs = base,
            updatedAtEpochMs = base,
            authConfig = TaskAuthorizationConfig(
                allowedTools = listOf(AuthorizedToolBinding("k1", "paos.todo", "Todo", "todo.list", "h1")),
                allowedDataClassifications = setOf("PUBLIC", "PRIVATE_CONTENT"),
                allowedCloudScopes = setOf("cloud.egress.content"),
                providerName = "P1",
                providerFingerprint = "fp1",
                authorizedRevision = 1,
                authorizedAtEpochMs = base,
                isAuthorized = true
            )
        )
        // Cosmetic title change does not alter scope
        assertFalse(ScheduleRepository.requiresReauthorization(orig, orig.copy(title = "Morning Renamed")))
        // Instruction, schedule time, provider, or tool changes MUST require re-authorization!
        assertTrue(ScheduleRepository.requiresReauthorization(orig, orig.copy(instruction = "Different prompt")))
        assertTrue(ScheduleRepository.requiresReauthorization(orig, orig.copy(localTime = "09:00")))
        assertTrue(ScheduleRepository.requiresReauthorization(orig, orig.copy(authConfig = orig.authConfig.copy(providerFingerprint = "fp2"))))
        assertTrue(ScheduleRepository.requiresReauthorization(orig, orig.copy(authConfig = orig.authConfig.copy(allowedTools = emptyList()))))
    }

    @Test
    fun `RunCoordinator enforces single active run and allows manual chat to cancel active background task`() = runBlocking {
        val coordinator = RunCoordinator()
        val bgStarted = CompletableDeferred<Unit>()
        val bgCancelled = CompletableDeferred<Unit>()

        val bgAcquire = coordinator.tryAcquire("bg-1", CoordinatedRunKind.PROACTIVE_AI, "Morning Briefing", taskId = "task-1")
        assertTrue(bgAcquire is RunAcquireResult.Acquired)
        val bgLease = (bgAcquire as RunAcquireResult.Acquired).lease

        val bgJob = launch {
            try {
                bgStarted.complete(Unit)
                delay(10_000L)
            } finally {
                bgCancelled.complete(Unit)
                bgLease.release()
            }
        }
        bgLease.attachJob(bgJob)
        bgStarted.await()

        // Second background task must be rejected immediately (no infinite queueing)
        val secondBg = coordinator.tryAcquire("bg-2", CoordinatedRunKind.PROACTIVE_RULE, "Todo Check", taskId = "task-2")
        assertTrue(secondBg is RunAcquireResult.Busy)
        assertTrue(coordinator.isBackgroundTaskRunning())

        // Manual chat explicitly cancels background task and acquires coordinator immediately
        assertTrue(coordinator.cancelActiveBackgroundTask())
        bgCancelled.await()

        val chatAcquire = coordinator.tryAcquire("chat-1", CoordinatedRunKind.MANUAL_CHAT, "User Chat")
        assertTrue(chatAcquire is RunAcquireResult.Acquired)
        assertFalse(coordinator.isBackgroundTaskRunning())
        assertNotNull(coordinator.activeRun.value)

        // cancelActiveBackgroundTask MUST NEVER cancel manual chat!
        assertFalse(coordinator.cancelActiveBackgroundTask())
        (chatAcquire as RunAcquireResult.Acquired).lease.release()
        assertNull(coordinator.activeRun.value)
    }
}
