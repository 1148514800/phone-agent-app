package com.paos.agent.core.autonomous

import com.paos.agent.core.AgentRunResult
import com.paos.agent.core.RunState
import com.paos.protocol.AapCodec
import com.paos.protocol.SideEffect
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

class BusinessOutcomeTest {
    private val app = "paos.alarm"
    private val target = """{"alarmId":"a1","expectedRevision":1}"""
    private val receipt = buildJsonObject {
        put("id", "a1")
        put("alarmId", "a1")
        put("revision", 2)
        put("enabled", false)
        put("state", "DISABLED")
        put("registered", false)
        put("matchesRequest", true)
        put("deleted", false)
        put("saved", true)
        put("issue", kotlinx.serialization.json.JsonNull)
    }
    private fun json(raw: String) = AapCodec.json.parseToJsonElement(raw).jsonObject
    private fun check(name: String, args: String, patch: String = "{}") =
        BusinessOutcomes.assess(app, "alarm.$name", json(args), JsonObject(receipt + json(patch)))

    @Test fun disabledDeleteAndDisabledEditsDoNotNeedRegistration() {
        assertEquals(BusinessOutcome.ALARM_DISABLED, check("create", """{"hour":6,"minute":0,"enabled":false}"""))
        assertEquals(BusinessOutcome.ALARM_DISABLED, check("update", target))
        assertEquals(BusinessOutcome.ALARM_DISABLED, check("set_enabled", """{"alarmId":"a1","expectedRevision":1,"enabled":false}"""))
        assertEquals(BusinessOutcome.ALARM_DELETED, check("delete", target, """{"deleted":true,"saved":false}"""))
        assertEquals(BusinessOutcome.ALARM_UNVERIFIED, check("delete", target))
        assertEquals(BusinessOutcome.ALARM_UNVERIFIED, check("update", target, """{"revision":3}"""))
        assertEquals(BusinessOutcome.ALARM_UNVERIFIED, check("create", """{"hour":8,"minute":0}"""))
        assertNull(BusinessOutcomes.assess("paos.notes", "alarm.create", json("{}"), receipt))
    }

    @Test fun registrationAndDegradedChannelAlwaysRequireIndependentChecks() {
        val args = """{"alarmId":"a1","expectedRevision":1,"enabled":true}"""
        assertEquals(BusinessOutcome.ALARM_EXACT_DENIED, check("set_enabled", args, """{"enabled":true,"state":"ERROR","issue":"EXACT_DENIED"}"""))
        assertEquals(BusinessOutcome.ALARM_NOT_REGISTERED, check("update", target, """{"enabled":true,"state":"PENDING"}"""))
        assertEquals(BusinessOutcome.ALARM_UNVERIFIED, check("update", target, """{"enabled":true,"state":"SCHEDULED","registered":true,"matchesRequest":false}"""))
        assertEquals(BusinessOutcome.ALARM_NOTIFICATION_RISK, check("update", target, """{"enabled":true,"state":"SCHEDULED","registered":true,"issue":"CHANNEL_BLOCKED"}"""))
        assertEquals(BusinessOutcome.ALARM_REGISTERED, check("set_enabled", args, """{"enabled":true,"state":"SCHEDULED","registered":true}"""))
        assertEquals(BusinessOutcome.ALARM_UNVERIFIED, BusinessOutcomes.assess(app, "alarm.update", json(target), JsonObject(receipt - "matchesRequest")))
        assertEquals(BusinessOutcome.ALARM_UNVERIFIED, BusinessOutcomes.assess(app, "alarm.create", json("{}"), null))
    }

    @Test fun explicitTimesAndSchedulesAreCheckedAgainstPhoneLocalTime() {
        val clock = Clock.fixed(Instant.parse("2026-12-31T16:30:00Z"), ZoneId.of("Asia/Shanghai"))
        fun mismatch(goal: String, args: String) = BusinessOutcomes.mismatch(goal, app, "alarm.create", json(args), clock)
        assertFalse(mismatch("明早七点半叫我", """{"hour":7,"minute":30,"date":"2027-01-02"}"""))
        assertTrue(mismatch("明早七点半叫我", """{"hour":7,"minute":30,"date":"2027-01-01"}"""))
        assertTrue(mismatch("明早七点半叫我", """{"hour":7,"minute":0,"date":"2027-01-02"}"""))
        assertTrue(mismatch("每天早上六点叫我", """{"hour":6,"minute":0,"weekdays":[1,2,3]}"""))
        assertFalse(mismatch("每周工作日六点半叫我", """{"hour":6,"minute":30,"weekdays":[5,2,3,4,1]}"""))
        assertFalse(mismatch("每周一三五早上六点叫我", """{"hour":6,"minute":0,"weekdays":[1,3,5]}"""))
        assertTrue(mismatch("每周一三五早上六点叫我", """{"hour":6,"minute":0,"weekdays":[1,2,3,4,5]}"""))
        assertTrue(BusinessOutcomes.mismatch("把起床闹钟的贪睡时间改成十分钟", app, "alarm.update",
            json("""{"snoozeMinutes":5}"""), clock))
        assertFalse(BusinessOutcomes.mismatch("Change the alarm snooze to 10 minutes", app, "alarm.update",
            json("""{"snoozeMinutes":10}"""), clock))
        assertTrue(mismatch("Create a disabled alarm", """{"hour":8,"minute":0}"""))
        assertFalse(mismatch("Create a disabled alarm", """{"hour":8,"minute":0,"enabled":false}"""))
        assertTrue(mismatch("如果明天有会议，设置七点的闹钟", """{"hour":9,"minute":0,"date":"2027-01-02"}"""))
        assertTrue(mismatch("Wake me up at 7 am", """{"hour":19,"minute":0}"""))
        assertFalse(mismatch("Set an alarm at 7:15 pm", """{"hour":19,"minute":15}"""))
        assertFalse(mismatch("二十分钟后叫我", """{"inMinutes":20}"""))
        assertTrue(mismatch("二十分钟后叫我", """{"inMinutes":2}"""))
        assertFalse(mismatch("在明早 08:00 的会议前一小时设置闹钟", """{"hour":7,"minute":0,"date":"2027-01-02"}"""))
    }

    @Test fun emptyCalendarRequiresWholeAuthorizedTargetDayAndCompletePage() {
        val goal = "如果明天有会议，就设置一个早上七点的闹钟"
        val clock = Clock.fixed(Instant.parse("2026-03-08T03:00:00Z"), ZoneId.of("America/New_York"))
        val event = TaskEvidenceRef(
            "s1", "c", "paos.calendar", "Calendar", "calendar.list", SideEffect.READ_ONLY, "SUCCESS",
            cloudEgressApproved = true, localVerifiedFields = mapOf(
                "emptyCalendar" to "true", "rangeStart" to "2026-03-08T00:00:00-05:00",
                "rangeEnd" to "2026-03-09T00:00:00-04:00"
            )
        )
        fun result(ev: TaskEvidenceRef) = BusinessOutcomes.emptyCalendar(goal, listOf(ev), clock)
        assertEquals(GoalVerificationStatus.COMPLETED, result(event)?.status)
        assertEquals(0, result(event)?.writeCommittedCount)
        assertNull(result(event.copy(cloudEgressApproved = false)))
        assertNull(result(event.copy(cloudEgressBlocked = true)))
        assertNull(result(event.copy(localVerifiedFields = event.localVerifiedFields - "emptyCalendar")))
        assertNull(result(event.copy(localVerifiedFields = event.localVerifiedFields + ("rangeStart" to "2026-03-08T08:00:00-04:00"))))
        assertNull(BusinessOutcomes.emptyCalendar("如果明天没有会议，就设置一个早上七点的闹钟", listOf(event), clock))
        assertNull(BusinessOutcomes.emptyCalendar("$goal，并添加待办", listOf(event), clock))
    }

    @Test fun adviceIsReadOnlyAndIndependentTodoCannotDisappearFromAnAlarmGoal() {
        for (goal in listOf("查看日程、待办和闹钟，给我建议，不要修改。", "Advice only. Do not create an alarm.")) {
            assertTrue(GoalRequirementExtractor.extract(goal).isEmpty())
        }
        for (goal in listOf("早上七点叫我并添加晨跑待办", "Wake me up at 7 am and add a running todo")) {
            assertEquals(setOf("paos.alarm", "paos.todo"),
                GoalRequirementExtractor.extract(goal).map { it.expectedAppIdHint }.toSet())
        }
    }

    @Test fun refusedAlarmStillShowsCommittedTodoAndPermissionHint() {
        val goal = "明天早上七点叫我，并添加晨跑待办"
        val denied = TaskEvidenceRef("s1", "a", app, "Alarm", "alarm.create", SideEffect.WRITE,
            "DENIED_PERMISSION", permissionDenied = true)
        val todo = TaskEvidenceRef("s2", "t", "paos.todo", "Todo", "todo.create", SideEffect.WRITE,
            "SUCCESS", writeCommitted = true, logicalOperationId = "op2")
        val result = AgentRunResult("test", RunState.COMPLETED, "已全部完成", emptyList())
        val evidence = listOf(todo, denied)
        val report = BusinessOutcomes.explainIncomplete(goal, evidence,
            GoalVerifier().verifyFastPath(goal, result, evidence, true))
        assertTrue(report.status != GoalVerificationStatus.COMPLETED)
        assertTrue(report.summary.contains("待办已创建"))
        assertTrue(report.summary.contains("闹钟授权"))
        assertFalse(report.summary.contains("已全部完成"))
    }

    @Test fun mixedWritesRemainCommittedAndCountOnceAcrossReplay() {
        val alarm = TaskEvidenceRef(
            "s1", "a", app, "Alarm", "alarm.create", SideEffect.WRITE, "SUCCESS_EGRESS_DENIED",
            writeCommitted = true, cloudEgressBlocked = true, logicalOperationId = "op1",
            businessOutcome = BusinessOutcome.ALARM_NOTIFICATIONS_DISABLED
        )
        val todo = TaskEvidenceRef("s2", "t", "paos.todo", "Todo", "todo.create", SideEffect.WRITE,
            "SUCCESS", writeCommitted = true, logicalOperationId = "op2")
        val result = AgentRunResult("test", RunState.COMPLETED, "已全部完成", emptyList())
        val report = GoalVerifier().verifyFastPath(
            "明天早上七点叫我，并添加晨跑待办", result,
            listOf(todo, alarm, alarm.copy(status = "REPLAYED")), true
        )
        assertEquals(GoalVerificationStatus.PARTIALLY_COMPLETED, report.status)
        assertEquals(2, report.writeCommittedCount)
        assertTrue(report.summary.contains("待办已创建"))
        assertTrue(report.summary.contains("但未注册"))
        val legacy = GoalVerifier().verifyFastPath("设个闹钟", result, listOf(alarm.copy(businessOutcome = null)), true)
        assertEquals(GoalVerificationStatus.UNVERIFIED, legacy.status)
    }
}
