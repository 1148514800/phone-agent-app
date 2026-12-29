package com.paos.agent.core

import com.paos.agent.core.autonomous.BusinessOutcomes
import com.paos.agent.core.autonomous.GoalVerificationReport
import com.paos.agent.core.autonomous.GoalVerificationStatus
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.time.*

/** Feed wrong model choices into the same write gate used by both task paths. */
class CalendarEvidenceTest {
    private val clock = Clock.fixed(Instant.parse("2027-02-27T10:00:00Z"), ZoneId.of("Asia/Shanghai"))
    private val day = LocalDate.parse("2027-02-28")
    private val goal = "明天第一个会议提前一小时叫我"
    private val none = page()
    private val proof = AlarmEvidence(clock).apply { record("alarm.list", buildJsonObject {}, none) }

    private fun event(
        id: String = "a", title: String = "产品会议", start: String = "2027-02-28T09:00:00+08:00",
        end: String = OffsetDateTime.parse(start).plusHours(1).toString(),
        zone: String = "Asia/Shanghai", revision: Int = 1
    ) = buildJsonObject {
        put("eventId", id)
        put("title", title)
        put("startAt", start)
        put("endAt", end)
        put("timeZone", zone)
        put("revision", revision)
    }

    private fun page(vararg rows: JsonObject, total: Int = rows.size, next: Int? = null) = buildJsonObject {
        put("items", JsonArray(rows.toList()))
        put("totalCount", total)
        put("hasMore", next != null)
        put("nextOffset", JsonPrimitive(next))
    }

    private fun range(date: LocalDate = day, zone: ZoneId = clock.zone, offset: Int = 0, firstHour: Int = 0) =
        buildJsonObject {
            put("rangeStart", date.atTime(firstHour, 0).atZone(zone).toOffsetDateTime().toString())
            put("rangeEnd", date.plusDays(1).atStartOfDay(zone).toOffsetDateTime().toString())
            put("offset", offset)
        }

    private fun alarm(hour: Int = 8, minute: Int = 0, date: LocalDate = day) = buildJsonObject {
        put("date", date.toString())
        put("hour", hour)
        put("minute", minute)
    }

    private fun gate(text: String = goal, target: JsonObject = alarm(), confirmed: Boolean = false) =
        proof.check(text, "alarm.create", target, confirmed)

    @Test fun wrongDateOrQueryThatCouldHaveMissedAnEarlierMeeting() {
        val later = day.plusDays(1)
        proof.record("calendar.list", range(later), page(event(start = "2027-03-01T09:00:00+08:00")))
        assertNotNull(gate(target = alarm(date = later)))
        proof.record("calendar.list", range(firstHour = 8), page(event()))
        assertNotNull(gate())
        proof.record("calendar.list", range(zone = ZoneId.of("UTC")), page(event()))
        assertNotNull(gate())
        proof.record("calendar.list", range(), page(event()))
        assertNull(gate())
        assertNotNull(gate(target = alarm(7)))
        assertNotNull(gate(target = alarm(9), confirmed = true))
    }

    @Test fun earliestTypedMatchNeedsEveryPageEvenAfterReadingAChosenDetail() {
        val walk = event("walk", "散步", "2027-02-28T06:00:00+08:00")
        val first = event("a")
        val later = event("b", "客户会议", "2027-02-28T11:00:00+08:00")
        proof.record("calendar.list", range(), page(walk, first, total = 3, next = 2))
        assertNotNull(gate())
        proof.record("calendar.get", buildJsonObject { put("eventId", "a") }, first)
        assertNotNull(gate())
        proof.record("calendar.list", range(offset = 2), page(later, total = 3))
        assertNull(gate())
        assertEquals(listOf("calendar.list" to range(), "calendar.list" to range(offset = 2)), proof.calendarReads())
        assertNotNull(gate(target = alarm(5)))
        assertNotNull(gate(target = alarm(10)))
        assertNotNull(gate("明天的会议提前一小时叫我"))
        assertNull(gate("明天客户会议提前一小时叫我", alarm(10)))
        assertNotNull(gate("明天客户会议提前一小时叫我"))
        assertNull(gate("明天标题为「产品会议」的会议提前一小时叫我"))
        assertNotNull(gate("明天标题为「产品」的会议提前一小时叫我"))
    }

    @Test fun meetingSynonymsCannotSkipCalendarEvidence() {
        val requests = listOf(
            "明天开会提前一小时叫我", "明天评审会提前一小时叫我", "明天讨论会提前一小时叫我",
            "Wake me one hour before my first stand-up tomorrow.",
            "Wake me one hour before my first conference tomorrow."
        )
        requests.forEach { assertNotNull(it, gate(it)) }
        proof.record("calendar.list", range(), page(event()))
        assertNull(gate(requests.first()))
        requests.drop(1).forEach { assertNotNull(it, gate(it)) }
    }

    @Test fun filterMeetingSubtypeBeforeRankingOrTestingACondition() {
        val review = event("a", "产品评审会")
        val later = "2027-02-28T11:00:00+08:00"
        val weekly = event("b", "产品周会", later)
        proof.record("calendar.list", range(), page(review, weekly))
        assertNull(gate("明天第一个会议提前一小时叫我"))
        assertNotNull(gate("明天第一个周会提前一小时叫我"))
        assertNull(gate("明天第一个产品周会提前一小时叫我", alarm(10)))
        assertNotNull(gate("明天第一个客户周会提前一小时叫我", alarm(10)))
        assertTrue(proof.noCalendarMatch("如果明天有早会，七点叫我。"))
        assertNotNull(gate("明天第一个周会或评审会提前一小时叫我"))
        proof.record("calendar.list", range(), page(review, event("b", "Sales Standup", later)))
        val en = "Wake me one hour before my first stand-up tomorrow."
        assertNotNull(gate(en))
        assertNull(gate(en, alarm(10)))
    }

    @Test fun pageHoleDuplicateChangedCountAndMixedFiltersReject() {
        fun first() = proof.record("calendar.list", range(), page(event(), total = 2, next = 1))
        val second = page(event("b", start = "2027-02-28T10:30:00+08:00"), total = 2)
        first()
        proof.record("calendar.list", range(offset = 2), second)
        assertNotNull(gate())
        first()
        proof.record("calendar.list", range(offset = 1), page(event(), total = 2))
        assertNotNull(gate())
        first()
        proof.record("calendar.list", range(offset = 1), page(event("c"), total = 3))
        assertNotNull(gate())
        first()
        proof.record("calendar.list", range(offset = 1, firstHour = 1), second)
        assertNotNull(gate())
        proof.record("calendar.list", range(), page(event(), total = 2))
        assertNotNull(gate())
    }

    @Test fun selectedIdMustBeReadAndALaterRevisionSupersedesPreviousChoices() {
        val id = "22222222-1111-4444-abcd-012345678901"
        val selected = "请先读取日历中的日程（eventId $id），在开始前 60 分钟设置闹钟。"
        val query = buildJsonObject { put("eventId", id) }
        proof.record("calendar.list", range(), page(event(id)))
        assertNotNull(gate(selected))
        proof.record("calendar.get", query, event("wrong"))
        assertNotNull(gate(selected))
        proof.record("calendar.list", range(), page(event(id)))
        proof.record("calendar.get", query, event(id))
        assertNull(gate(selected))
        assertEquals(listOf("calendar.get" to query), proof.calendarReads())
        proof.record("calendar.get", query, event(id, start = "2027-02-28T11:00:00+08:00", revision = 2))
        assertNotNull(gate(selected))
        assertNull(gate(selected, alarm(10)))
        assertNotNull(gate(target = alarm(10)))
        proof.invalidateCalendar()
        assertNotNull(gate(selected, alarm(10)))
    }

    @Test fun conditionFalseAndUnknownAreBothNonWritableButNotInterchangeable() {
        val condition = "如果明天上午有会议，设置早上七点的闹钟。"
        assertFalse(proof.noCalendarMatch(condition))
        proof.record("calendar.list", range(), page(event("x", "散步"), total = 2, next = 1))
        assertFalse(proof.noCalendarMatch(condition))
        assertNotNull(gate(condition, alarm(7)))
        proof.record("calendar.list", range(offset = 1), page(event("later", start = "2027-02-28T14:00:00+08:00"), total = 2))
        assertTrue(proof.noCalendarMatch(condition))
        assertNotNull(gate(condition, alarm(7)))
        proof.record("calendar.list", range(), page(event()))
        assertFalse(proof.noCalendarMatch(condition))
        assertNull(gate(condition, alarm(7)))
        assertNotNull(gate(condition, alarm(6)))
        assertNotNull(gate("如果明天没有会议，设置早上七点的闹钟。", alarm(7)))
    }

    @Test fun midnightDoesNotImplyAllDayButAWholeDayOrExplicitAllDayIsNotATime() {
        val midnight = "2027-02-28T00:00:00+08:00"
        val previous = alarm(23, date = day.minusDays(1))
        proof.record("calendar.list", range(), page(event(start = midnight)))
        assertNull(gate(target = previous))
        proof.record("calendar.list", range(), page(event(start = midnight, end = "2027-03-01T00:00:00+08:00")))
        assertNotNull(gate(target = previous))
        assertFalse(proof.noCalendarMatch("如果明天有会议，七点叫醒我。"))
        proof.record("calendar.list", range(), page(JsonObject(event() + ("allDay" to JsonPrimitive(true)))))
        assertNotNull(gate())
        proof.record("calendar.list", range(), page(JsonObject(event() + ("type" to JsonPrimitive("flight")))))
        assertNotNull(gate())
    }

    @Test fun explicitUserZoneControlsDateAndInstantThenConvertsToDevice() {
        val text = "按纽约时间明天第一个会议提前一小时叫我"
        val item = event(start = "2027-02-28T00:15:00-05:00", zone = "America/New_York")
        proof.record("calendar.list", range(), page(item))
        assertNotNull(gate(text, alarm(12, 15)))
        proof.record("calendar.list", range(zone = ZoneId.of("America/New_York")), page(item))
        assertNull(gate(text, alarm(12, 15)))
        assertNotNull(gate(text, alarm(23, 15, day.minusDays(1))))
        proof.record("calendar.list", range(), page(event(zone = "Europe/London")))
        assertNotNull(gate())
    }

    @Test fun dstUsesInstantSubtractionAndRejectsAmbiguousAlarmWallTime() {
        val ny = ZoneId.of("America/New_York")
        fun check(date: String, start: String, hour: Int): String? {
            val local = LocalDate.parse(date)
            val zoneClock = Clock.fixed(local.minusDays(1).atStartOfDay(ny).toInstant(), ny)
            val dst = AlarmEvidence(zoneClock)
            dst.record("alarm.list", buildJsonObject {}, none)
            dst.record("calendar.list", range(local, ny), page(event(start = start, zone = ny.id)))
            return dst.check(goal, "alarm.create", alarm(hour, 30, local), false)
        }
        assertNull(check("2027-03-14", "2027-03-14T03:30:00-04:00", 1))
        assertNotNull(check("2027-03-14", "2027-03-14T03:30:00-04:00", 2))
        assertNotNull(check("2027-11-07", "2027-11-07T02:30:00-05:00", 1))
    }

    @Test fun quotedCalendarTitlesAreLiteralAndAreIndependentOfHabitOrConditionalTime() {
        val tag = "Mock-123 会议"
        val items = page(event("x", "其他会议", "2027-02-28T07:00:00+08:00"), event("b", tag))
        proof.record("calendar.list", range(), items)
        assertNull(gate("根据明天第一个标题为「$tag」的会议，提前三十分钟设置闹钟。", alarm(8, 30)))
        assertNull(gate("明天标题为「$tag」的会议提前一小时叫醒我。"))
        val habit = "按照我平时的起床习惯，结合明天标题为「$tag」的会议安排设置闹钟。"
        assertNull(proof.check(habit, "alarm.create", alarm(8), false, hasMemory = true))
        assertNotNull(proof.check(habit, "alarm.create", alarm(9), false, hasMemory = true))
        assertNull(gate("如果明天有标题为「$tag」的会议，设置早上七点的闹钟。", alarm(7)))
        assertTrue(proof.noCalendarMatch("如果明天有标题为「Mock」的会议，设置早上七点的闹钟。"))
    }

    @Test fun englishAndChineseFilterMeetingTimeAndTitleBeforeCalculatingLead() {
        val later = event("b", "Sales meeting", "2027-02-28T11:00:00+08:00")
        proof.record("calendar.list", range(), page(event(), later))
        assertNull(gate("Wake me one hour before my first meeting tomorrow."))
        assertNull(gate("Wake me 1 hour before my Sales meeting tomorrow.", alarm(10)))
        assertNotNull(gate("Wake me 1 hour before my Sales meeting tomorrow."))
        assertNull(gate("明天上午十一点的会议提前一小时叫我", alarm(10)))
        assertNotNull(gate("明天上午十一点的会议提前一小时叫我"))
        assertNotNull(gate("明天上午十点的会议提前一小时叫我", alarm(9)))
    }

    @Test fun neverAcceptOneComponentOfAnAmbiguousLead() {
        proof.record("calendar.list", range(), page(event()))
        assertNull(gate("明天第一个会议提前半小时叫我", alarm(8, 30)))
        assertNotNull(gate("明天第一个会议提前半分钟叫我", alarm(8, 30)))
        assertNotNull(gate("明天第一个会议提前一小时三十分钟叫我"))
        assertNotNull(gate("明天第一个会议提前一小时左右叫我"))
        assertNotNull(gate("Wake me 1 hour and 30 minutes before my first meeting tomorrow.", alarm(8, 30)))
        assertNotNull(gate("Wake me 1.5 hours before my first meeting tomorrow.", alarm(4)))
    }

    @Test fun pastAlarmCannotBeMovedIntoTomorrow() {
        val today = day.minusDays(1)
        proof.record("calendar.list", range(today), page(event(start = "2027-02-27T18:30:00+08:00")))
        val text = "今天第一个会议提前一小时叫我"
        assertNotNull(gate(text, alarm(17, 30, today)))
        assertNotNull(gate(text, alarm(17, 30, day)))
    }

    private val each = "明天每场会议分别提前一小时设置闹钟"
    private val second = event("b", start = "2027-02-28T11:00:00+08:00")
    private fun receipt(id: String) = buildJsonObject {
        put("id", id)
        put("alarmId", id)
        put("saved", true)
        put("matchesRequest", true)
    }

    @Test fun incompleteBatchIsNotAnOverallSuccessEvenAfterOneVerifiedWrite() {
        val claimed = GoalVerificationReport(GoalVerificationStatus.COMPLETED, "全部完成")
        assertEquals(GoalVerificationStatus.UNVERIFIED, BusinessOutcomes.requireAssociations(each, proof, claimed).status)
        assertNull(proof.calendarProgress(goal))
        assertNull(proof.calendarProgress("查看明天所有会议和闹钟"))
        assertNull(proof.calendarProgress("根据照片中的所有会议提前一小时设置闹钟"))
        assertEquals(CalendarProgress(null, 0), proof.calendarProgress(each))
        proof.record("calendar.list", range(), page(event(), total = 2, next = 1))
        assertNull(proof.calendarProgress(each)?.missing)
        proof.record("calendar.list", range(offset = 1), page(second, total = 2))
        val before = checkNotNull(proof.calendarProgress(each))
        assertEquals(2, before.missing)
        assertFalse(before.complete)
        assertNull(gate(each, alarm(10)))
        assertEquals(before, proof.calendarProgress(each))
        proof.record("alarm.create", alarm(10), receipt("second"))
        proof.record("alarm.create", alarm(10), receipt("second"))
        val half = checkNotNull(proof.calendarProgress(each))
        assertEquals(CalendarProgress(2, 1), half)
        assertEquals(1, half.missing)
        assertFalse(half.complete)
        val partial = BusinessOutcomes.requireAssociations(each, proof, claimed)
        assertEquals(GoalVerificationStatus.PARTIALLY_COMPLETED, partial.status)
        assertEquals("ALARM_INCOMPLETE_SOURCE_SET", partial.unverifiedReasonCode)
        assertFalse(partial.summary.contains("全部完成"))
        assertNotNull(gate(each, alarm(10), confirmed = true))
        assertNull(gate(each))
        proof.record("alarm.create", alarm(), receipt("first"))
        val done = checkNotNull(proof.calendarProgress(each))
        assertEquals(0, done.missing)
        assertTrue(done.complete)
        assertEquals(claimed, BusinessOutcomes.requireAssociations(each, proof, claimed))
        assertEquals(partial, BusinessOutcomes.requireAssociations(each, proof, partial))
        assertFalse(checkNotNull(proof.calendarProgress(each.replace("一小时", "两小时"))).complete)
        assertTrue(checkNotNull(proof.calendarProgress("Set an alarm one hour before every meeting tomorrow.")).complete)
    }

    @Test fun shorterNewListAndChangedRevisionCannotEraseUnfinishedWork() {
        proof.record("calendar.list", range(), page(event(), second))
        assertNull(gate(each))
        proof.record("alarm.create", alarm(), receipt("first"))
        proof.record("calendar.list", range(), page(event()))
        assertEquals(CalendarProgress(null, 1), proof.calendarProgress(each))
        proof.record("calendar.list", range(), page(event(revision = 2), second))
        assertNotNull(gate(each, alarm(10)))
        assertFalse(checkNotNull(proof.calendarProgress(each)).complete)
        proof.invalidateCalendar()
        assertEquals(CalendarProgress(null, 1), proof.calendarProgress(each))
        proof.record("calendar.list", range(), page(event(), second))
        assertEquals(CalendarProgress(2, 1), proof.calendarProgress(each))
    }

    @Test fun unrelatedReplayOrReusedAlarmDoesNotCompleteAnotherEvent() {
        proof.record("calendar.list", range(), page(event(), second))
        proof.record("alarm.create", alarm(6), receipt("unrelated"))
        assertEquals(CalendarProgress(2, 0), proof.calendarProgress(each))
        assertNull(gate(each))
        proof.record("alarm.create", alarm(), receipt("same"))
        val update = JsonObject(alarm(10) + ("alarmId" to JsonPrimitive("same")))
        assertNotNull(proof.check(each, "alarm.update", update, true))
        assertNull(gate(each, alarm(10)))
        proof.record("alarm.create", alarm(10), receipt("same"))
        assertEquals(CalendarProgress(2, 1), proof.calendarProgress(each))
    }

    @Test fun zeroMatchesOrInvalidReceiptCannotPassVacuously() {
        proof.record("calendar.list", range(), page())
        assertFalse(checkNotNull(proof.calendarProgress(each)).complete)
        proof.record("calendar.list", range(), page(event()))
        assertNull(gate(each))
        proof.record("alarm.create", alarm(), JsonObject(receipt("one") + ("saved" to JsonPrimitive(false))))
        assertFalse(checkNotNull(proof.calendarProgress(each)).complete)
    }

    @Test fun eachEventMapsToItsOwnTimeAndCanBeConsumedOnlyOnce() {
        val text = "明天每场会议分别提前一小时设置闹钟"
        proof.record("calendar.list", range(), page(event(), event("b", start = "2027-02-28T11:00:00+08:00")))
        assertNull(gate(text))
        proof.record("alarm.create", alarm(), buildJsonObject {})
        assertNotNull(gate(text, confirmed = true))
        assertNotNull(gate(text, alarm(9)))
        assertNull(gate(text, alarm(10)))
    }

    @Test fun actualLeadMustMatchTheSameDayAndTheSelectedInstant() {
        val request = "根据明天的会议设置闹钟"
        assertFalse(proof.needsLead(request))
        proof.record("calendar.list", range(), page(event()))
        assertTrue(proof.needsLead(request))
        assertNotNull(proof.check(request, "alarm.create", alarm(8, 30), false))
        assertNull(proof.check(request, "alarm.create", alarm(8, 30), false, lead = 30))
        assertNotNull(proof.check(request, "alarm.create", alarm(8, 0), false, lead = 30))
        proof.record("calendar.list", range(), page(event(), event(id = "b")))
        assertFalse(proof.needsLead(request))
        assertNotNull(proof.check(request, "alarm.create", alarm(8, 30), false, lead = 30))
    }

    @Test fun bindNoteAndCalendarToTheProposedTodoAndRecheckBothSources() {
        val text = "根据明天的会议和相关笔记创建待办"
        val query = buildJsonObject { put("noteId", "n") }
        fun row(revision: Int) = buildJsonObject {
            put("noteId", "n"); put("revision", revision); put("title", "产品会议")
            put("content", "检查供货清单")
        }
        fun validate(title: String = "产品会议 09:00 检查清单", due: String = day.toString()) =
            proof.sourceTimes.check(text, "todo.create", buildJsonObject {
                put("title", title); put("dueDate", due)
            }, calendar = proof.calendar)
        proof.record("calendar.list", range(), page(event()))
        assertNotNull(validate())
        proof.record("notes.list", buildJsonObject {}, page(row(7)))
        proof.record("notes.get", query, row(8))
        assertNotNull(validate())
        proof.record("notes.get", query, row(7))
        assertNotNull(validate("产品会议 10:00 检查清单"))
        assertNotNull(validate("产品会议 09:00 寄送材料"))
        assertNotNull(validate("订货会议 检查清单"))
        assertNotNull(validate(due = day.plusDays(1).toString()))
        assertNull(validate())
        assertEquals(setOf("calendar.list", "notes.list", "notes.get"), proof.sourceTimes.reads().map { it.first }.toSet())
        proof.record("calendar.list", range(), page(event(), total = 2, next = 1))
        assertNotNull(validate())
        proof.record("calendar.list", range(day.plusDays(1)), page())
        assertNotNull(validate())
    }

    @Test fun realNotesContractBindsNamedNoteSeparatelyFromCalendarInEitherClauseOrder() {
        val query = buildJsonObject { put("noteId", "n") }
        val created = "2027-02-20T08:00:00+08:00"
        val content = "准备供货清单"
        fun readNote(length: Int = content.length, updated: String = created, title: String = "采购记录") {
            proof.record("notes.list", buildJsonObject {}, page(buildJsonObject {
                put("noteId", "n"); put("title", title); put("createdAt", created); put("contentLength", length)
            }))
            proof.record("notes.get", query, buildJsonObject {
                put("noteId", "n"); put("title", title); put("content", content)
                put("createdAt", created); put("updatedAt", updated)
            })
        }
        val before = "根据明天的会议《产品会议》和笔记《采购记录》创建待办"
        val after = "创建待办，结合《采购记录》笔记和明天的会议"
        val english = "Create a todo based on tomorrow's meeting and the note named “采购记录”"
        fun validate(text: String) = proof.sourceTimes.check(text, "todo.create", buildJsonObject {
            put("title", "产品会议 准备供货清单")
        }, calendar = proof.calendar)
        proof.record("calendar.list", range(), page(event()))
        assertNotNull(validate(after))
        assertNotNull(validate(english))
        readNote(length = content.length + 1)
        assertNotNull(validate(before))
        readNote(updated = "2027-02-19T08:00:00+08:00")
        assertNotNull(validate(after))
        readNote(title = "产品会议")
        assertNotNull(validate(before))
        readNote()
        assertNotNull(validate(before.replace("产品会议", "销售会议")))
        assertNull(validate(before))
        assertNull(validate(after))
        assertNull(validate(english))
        assertEquals(setOf("calendar.list", "notes.list", "notes.get"), proof.sourceTimes.reads().map { it.first }.toSet())
    }

    @Test fun eventLabelClockAndGenericWordsCannotStandInForRelatedNoteEvidence() {
        val query = buildJsonObject { put("noteId", "n") }
        val row = buildJsonObject {
            put("noteId", "n"); put("title", "资料"); put("revision", 1)
            put("content", "产品会议 09:00 准备供货清单")
        }
        proof.record("calendar.list", range(), page(event()))
        proof.record("notes.list", buildJsonObject {}, page(row))
        proof.record("notes.get", query, row)
        fun validate(body: String) = proof.sourceTimes.check(
            "创建待办，根据明天的会议《产品会议》和相关笔记", "todo.create",
            buildJsonObject { put("title", body) }, calendar = proof.calendar
        )
        assertNotNull(validate("产品会议 09:00 准备护照"))
        assertNull(validate("产品会议 09:00 整理清单"))
    }
}
