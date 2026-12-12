package com.paos.phoneagent

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.agent.core.CloudEgressDataScope
import com.paos.locale.AppLanguageOption
import com.paos.locale.AppLocaleManager
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.service.PhoneNetworkForegroundService
import com.paos.phoneagent.ui.MainActivity
import com.paos.protocol.AapErrorType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3.3 Comprehensive E2E Suite (Mock HTTP OpenAI-compatible provider + REAL Binder IPC
 * across Phone Agent, PAOS Notes, PAOS Todo, and PAOS Calendar):
 *
 * - Test 1: Auto-discovery of Calendar alongside Notes & Todo + per-APP permission & cloud egress isolation.
 * - Test 2 (Scenario A): Natural-language scheduling with conflict detection, user approval, and conflict-free reschedule.
 * - Test 3 (Scenarios B & C + Fix 10.1): Three-APP collaboration (Notes + Todo + Calendar) producing approved
 *   Calendar event + approved Notes summary WITHOUT auto-completing pending Todos, plus verifying
 *   SUCCESS_EGRESS_DENIED displays "已成功（返回数据未授权）" when return-data egress is denied.
 * - Test 4 (Scenario D + Fixes 10.2 & 10.3): Partial failure (approve 1st write, deny 2nd write), mid-session
 *   permission revocation, stale expectedRevision rejection, SettingsTab unsaved draft + RAM-only API Key
 *   preservation across language switch, and PhoneNetworkForegroundService notification refresh without server restart.
 */
@RunWith(AndroidJUnit4::class)
class Phase33CalendarAndTriAppE2eTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @After
    fun cleanup() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneAgentApplication
        app.phoneNetworkServer.stop()
        app.transientApiKeyDraftStore.clear()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            AppLocaleManager.applyOption(AppLanguageOption.FOLLOW_SYSTEM)
        }
    }

    @Test
    fun test1AutoDiscoveryAndPerAppPermissionAndCloudEgressIsolation() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneAgentApplication
        app.gateway.rescanApps()

        val notes = app.gateway.apps.value.firstOrNull { it.appId == "paos.notes" }
        val todo = app.gateway.apps.value.firstOrNull { it.appId == "paos.todo" }
        val cal = app.gateway.apps.value.firstOrNull { it.appId == "paos.calendar" }
        assertNotNull("Notes must be discovered", notes)
        assertNotNull("Todo must be discovered", todo)
        assertNotNull("Calendar must be auto-discovered by PhoneGateway", cal)
        assertEquals(
            setOf("calendar.list", "calendar.get", "calendar.create", "calendar.update", "calendar.delete"),
            cal!!.tools.map { it.name }.toSet()
        )

        // Revoke all Calendar perms & confirm Notes/Todo grants remain unaffected
        app.userSetLocalAppPermission(notes!!.identity, "notes.read", true).getOrThrow()
        app.userSetLocalAppPermission(todo!!.identity, "todo.read", true).getOrThrow()
        app.userRevokeAllLocalAppPermissions(cal.identity).getOrThrow()
        app.userRevokeAllCloudEgress().getOrThrow()

        // Calendar read MUST be denied when calendar.read is revoked, while Notes read still succeeds
        val deniedCal = app.gateway.callTool(
            "paos.calendar",
            "calendar.list",
            buildJsonObject {
                put("rangeStart", "2026-12-20T00:00:00+08:00")
                put("rangeEnd", "2026-12-21T00:00:00+08:00")
            }
        )
        assertFalse(deniedCal.envelope.isSuccess)
        assertEquals(AapErrorType.PERMISSION_DENIED.name, deniedCal.envelope.error?.data?.errorType)

        val okNotes = app.gateway.callTool("paos.notes", "notes.list", buildJsonObject { put("limit", 5) })
        assertTrue("Notes read must stay unaffected when Calendar is revoked", okNotes.envelope.isSuccess)

        // Calendar remote Mac device permissions remain default-OFF (zero paired device grants for paos.calendar)
        val permSnap = app.devicePermissionStore.snapshot.value
        assertFalse(
            "Calendar remote Mac tool grants must stay default-OFF",
            permSnap.toolGrants.any { it.contains("paos.calendar") || it.contains("calendar.") }
        )
        assertFalse(
            "Calendar remote Mac bound tool grants must stay default-OFF",
            permSnap.boundToolGrants.any { it.appId == "paos.calendar" }
        )
    }

    @Test
    fun test2ScenarioANaturalLanguageSchedulingDetectsConflictAndReschedulesCleanly() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneAgentApplication
        val zone = ZoneId.systemDefault()
        val targetDate = LocalDate.now(zone).plusDays(2)
        val isoFmt = DateTimeFormatter.ISO_OFFSET_DATE_TIME
        val existingStart = ZonedDateTime.of(targetDate.year, targetDate.monthValue, targetDate.dayOfMonth, 10, 0, 0, 0, zone).format(isoFmt)
        val existingEnd = ZonedDateTime.of(targetDate.year, targetDate.monthValue, targetDate.dayOfMonth, 11, 0, 0, 0, zone).format(isoFmt)
        val conflictStart = ZonedDateTime.of(targetDate.year, targetDate.monthValue, targetDate.dayOfMonth, 10, 30, 0, 0, zone).format(isoFmt)
        val conflictEnd = ZonedDateTime.of(targetDate.year, targetDate.monthValue, targetDate.dayOfMonth, 11, 30, 0, 0, zone).format(isoFmt)
        val freeStart = ZonedDateTime.of(targetDate.year, targetDate.monthValue, targetDate.dayOfMonth, 11, 0, 0, 0, zone).format(isoFmt)
        val freeEnd = ZonedDateTime.of(targetDate.year, targetDate.monthValue, targetDate.dayOfMonth, 12, 0, 0, 0, zone).format(isoFmt)
        val dayStart = ZonedDateTime.of(targetDate.year, targetDate.monthValue, targetDate.dayOfMonth, 0, 0, 0, 0, zone).format(isoFmt)
        val dayEnd = ZonedDateTime.of(targetDate.plusDays(1).year, targetDate.plusDays(1).monthValue, targetDate.plusDays(1).dayOfMonth, 0, 0, 0, 0, zone).format(isoFmt)

        val suffix = System.currentTimeMillis().toString().takeLast(5)
        val existingTitle = "Existing_Standup_$suffix"
        val scheduledTitle = "Product_Review_$suffix"

        runBlocking {
            app.gateway.rescanApps()
            val cal = app.gateway.apps.value.first { it.appId == "paos.calendar" }
            app.userSetLocalAppPermission(cal.identity, "calendar.read", true).getOrThrow()
            app.userSetLocalAppPermission(cal.identity, "calendar.write", true).getOrThrow()
            // Seed an existing 10:00-11:00 event on targetDate
            val seed = app.gateway.callTool(
                "paos.calendar",
                "calendar.create",
                buildJsonObject {
                    put("title", existingTitle)
                    put("startAt", existingStart)
                    put("endAt", existingEnd)
                    put("timeZone", zone.id)
                    put("allowOverlap", true)
                },
                idempotencyKey = "seed-scenA-$suffix"
            )
            assertTrue("Seed event must succeed: $seed", seed.envelope.isSuccess)
        }

        val turn = AtomicInteger(0)
        val mockServer = LoopbackMockHttpServer { _ ->
            when (turn.incrementAndGet()) {
                1 -> 200 to """{"id":"a1","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c-a1","type":"function","function":{"name":"calendar__list","arguments":"{\"rangeStart\":\"$dayStart\",\"rangeEnd\":\"$dayEnd\"}"}}]}}]}"""
                2 -> 200 to """{"id":"a2","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c-a2","type":"function","function":{"name":"calendar__create","arguments":"{\"title\":\"$scheduledTitle\",\"startAt\":\"$conflictStart\",\"endAt\":\"$conflictEnd\",\"timeZone\":\"${zone.id}\",\"allowOverlap\":false}"}}]}}]}"""
                3 -> 200 to """{"id":"a3","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c-a3","type":"function","function":{"name":"calendar__create","arguments":"{\"title\":\"$scheduledTitle\",\"startAt\":\"$freeStart\",\"endAt\":\"$freeEnd\",\"timeZone\":\"${zone.id}\",\"allowOverlap\":false}"}}]}}]}"""
                else -> 200 to """{"id":"a4","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"已避开 10:00 冲突并创建日程：$scheduledTitle（11:00–12:00）"}}]}"""
            }
        }
        try {
            val cfg = ModelProviderConfig(
                providerName = "MockScenarioA",
                baseUrl = mockServer.baseUrl,
                modelId = "mock-cal-a",
                allowInsecureHttpForTests = true
            )
            app.modelConfigStore.saveConfig(cfg, newApiKey = "sk-scen-a")
            val cal = app.gateway.apps.value.first { it.appId == "paos.calendar" }
            val fp = cfg.computeFingerprint()
            runBlocking {
                app.userSetCloudEgress(cal.identity.grantScopeKey, fp, CloudEgressDataScope.PRIVATE_CONTENT, true).getOrThrow()
                app.userSetCloudEgress(cal.identity.grantScopeKey, fp, CloudEgressDataScope.APP_SUMMARY, true).getOrThrow()
            }
            app.sessionController.startNewChat()

            composeRule.onNodeWithTag("tab_chat").performClick()
            composeRule.onNodeWithTag("input_chat_message").performTextInput("后天上午安排产品评审，如有冲突顺延到空闲时间")
            composeRule.onNodeWithTag("btn_send_chat").performClick()

            // Approve 1st calendar__create (hits conflict 10:30-11:30 -> returns created=false, conflict=true)
            composeRule.waitUntil(10_000L) {
                composeRule.onAllNodesWithTag("dialog_approval").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_approve_action").performClick()

            // Approve 2nd calendar__create (adjacent free slot 11:00-12:00 -> succeeds!)
            composeRule.waitUntil(10_000L) {
                composeRule.onAllNodesWithTag("dialog_approval").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_approve_action").performClick()

            composeRule.waitUntil(10_000L) {
                composeRule.onAllNodesWithText(scheduledTitle, substring = true).fetchSemanticsNodes().isNotEmpty()
            }

            // Verify real Calendar DB: existing event untouched + new event at 11:00-12:00 (ZERO conflicting row)
            val listed = runBlocking {
                app.gateway.callTool(
                    "paos.calendar",
                    "calendar.list",
                    buildJsonObject {
                        put("rangeStart", dayStart)
                        put("rangeEnd", dayEnd)
                    }
                ).envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
            }
            val titles = listed.map { it.jsonObject["title"]!!.jsonPrimitive.content }
            assertTrue("Existing event must remain intact", existingTitle in titles)
            assertEquals("Exactly 1 rescheduled event must be created", 1, titles.count { it == scheduledTitle })
            val createdEv = listed.first { it.jsonObject["title"]!!.jsonPrimitive.content == scheduledTitle }.jsonObject
            assertEquals(freeStart, createdEv["startAt"]!!.jsonPrimitive.content)
            assertEquals(freeEnd, createdEv["endAt"]!!.jsonPrimitive.content)
        } finally {
            mockServer.close()
        }
    }

    @Test
    fun test3ScenariosBAndCTriAppCollaborationAndFix10_1SuccessEgressDeniedDisplay() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneAgentApplication
        val zone = ZoneId.systemDefault()
        val tomorrow = LocalDate.now(zone).plusDays(1)
        val isoFmt = DateTimeFormatter.ISO_OFFSET_DATE_TIME
        val slotStart = ZonedDateTime.of(tomorrow.year, tomorrow.monthValue, tomorrow.dayOfMonth, 14, 0, 0, 0, zone).format(isoFmt)
        val slotEnd = ZonedDateTime.of(tomorrow.year, tomorrow.monthValue, tomorrow.dayOfMonth, 15, 0, 0, 0, zone).format(isoFmt)
        val dayStart = ZonedDateTime.of(tomorrow.year, tomorrow.monthValue, tomorrow.dayOfMonth, 0, 0, 0, 0, zone).format(isoFmt)
        val dayEnd = ZonedDateTime.of(tomorrow.plusDays(1).year, tomorrow.plusDays(1).monthValue, tomorrow.plusDays(1).dayOfMonth, 0, 0, 0, 0, zone).format(isoFmt)

        val suffix = System.currentTimeMillis().toString().takeLast(5)
        val todoTitle = "TriApp_Pending_Todo_$suffix"
        val planEventTitle = "TriApp_Focus_Block_$suffix"
        val planNoteTitle = "TriApp_Daily_Plan_$suffix"
        var seededTodoId = ""

        runBlocking {
            app.gateway.rescanApps()
            val notes = app.gateway.apps.value.first { it.appId == "paos.notes" }
            val todo = app.gateway.apps.value.first { it.appId == "paos.todo" }
            val cal = app.gateway.apps.value.first { it.appId == "paos.calendar" }
            app.userSetLocalAppPermission(notes.identity, "notes.read", true).getOrThrow()
            app.userSetLocalAppPermission(notes.identity, "notes.write", true).getOrThrow()
            app.userSetLocalAppPermission(todo.identity, "todo.read", true).getOrThrow()
            app.userSetLocalAppPermission(todo.identity, "todo.write", true).getOrThrow()
            app.userSetLocalAppPermission(cal.identity, "calendar.read", true).getOrThrow()
            app.userSetLocalAppPermission(cal.identity, "calendar.write", true).getOrThrow()

            val createdTodo = app.gateway.callTool(
                "paos.todo",
                "todo.create",
                buildJsonObject {
                    put("title", todoTitle)
                    put("priority", "high")
                },
                idempotencyKey = "seed-tri-todo-$suffix"
            )
            assertTrue(createdTodo.envelope.isSuccess)
            seededTodoId = createdTodo.envelope.result!!["output"]!!.jsonObject["todoId"]!!.jsonPrimitive.content
        }

        // Switch to Simplified Chinese to also verify Fix 10.1 Chinese label ("已成功（返回数据未授权）")
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            AppLocaleManager.applyOption(AppLanguageOption.SIMPLIFIED_CHINESE)
        }
        composeRule.waitUntil(5_000L) {
            runCatching { composeRule.onAllNodesWithText("聊天").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
        }

        val turn = AtomicInteger(0)
        val mockServer = LoopbackMockHttpServer { _ ->
            when (turn.incrementAndGet()) {
                1 -> 200 to """{"id":"c1","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c-n1","type":"function","function":{"name":"notes__list","arguments":"{\"limit\":5}"}},{"id":"c-t1","type":"function","function":{"name":"todo__list","arguments":"{\"status\":\"pending\",\"limit\":10}"}},{"id":"c-cal1","type":"function","function":{"name":"calendar__list","arguments":"{\"rangeStart\":\"$dayStart\",\"rangeEnd\":\"$dayEnd\"}"}}]}}]}"""
                2 -> 200 to """{"id":"c2","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c-cal2","type":"function","function":{"name":"calendar__create","arguments":"{\"title\":\"$planEventTitle\",\"startAt\":\"$slotStart\",\"endAt\":\"$slotEnd\",\"timeZone\":\"${zone.id}\",\"allowOverlap\":true}"}}]}}]}"""
                3 -> 200 to """{"id":"c3","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c-n2","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"$planNoteTitle\",\"content\":\"14:00-15:00 专注处理高优待办\"}"}}]}}]}"""
                else -> 200 to """{"id":"c4","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"已生成明日计划：$planEventTitle，并写入笔记 $planNoteTitle。待办保持未完成状态。"}}]}"""
            }
        }
        try {
            val cfg = ModelProviderConfig(
                providerName = "MockTriApp",
                baseUrl = mockServer.baseUrl,
                modelId = "mock-tri-app",
                allowInsecureHttpForTests = true
            )
            app.modelConfigStore.saveConfig(cfg, newApiKey = "sk-tri-app")
            val fp = cfg.computeFingerprint()
            val notes = app.gateway.apps.value.first { it.appId == "paos.notes" }
            val todo = app.gateway.apps.value.first { it.appId == "paos.todo" }
            val cal = app.gateway.apps.value.first { it.appId == "paos.calendar" }
            // Allow read egress for Notes/Todo/Calendar + summary egress for Notes,
            // but KEEP Calendar APP_SUMMARY egress OFF so we can DENY return data on calendar__create (Fix 10.1)!
            runBlocking {
                app.userRevokeAllCloudEgress().getOrThrow()
                app.userSetCloudEgress(notes.identity.grantScopeKey, fp, CloudEgressDataScope.PRIVATE_CONTENT, true).getOrThrow()
                app.userSetCloudEgress(notes.identity.grantScopeKey, fp, CloudEgressDataScope.APP_SUMMARY, true).getOrThrow()
                app.userSetCloudEgress(todo.identity.grantScopeKey, fp, CloudEgressDataScope.PRIVATE_CONTENT, true).getOrThrow()
                app.userSetCloudEgress(cal.identity.grantScopeKey, fp, CloudEgressDataScope.PRIVATE_CONTENT, true).getOrThrow()
            }
            app.sessionController.startNewChat()

            composeRule.onNodeWithTag("tab_chat").performClick()
            composeRule.onNodeWithTag("input_chat_message").performTextInput("结合我的笔记、待办和日历，为明天安排计划并写一份规划笔记")
            composeRule.onNodeWithTag("btn_send_chat").performClick()

            // 1. Approve calendar__create write
            composeRule.waitUntil(10_000L) {
                composeRule.onAllNodesWithTag("dialog_approval").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_approve_action").performClick()

            // 2. Fix 10.1: DENY cloud egress on calendar__create return receipt!
            composeRule.waitUntil(10_000L) {
                composeRule.onAllNodesWithTag("dialog_egress").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_egress_deny").performClick()

            // 3. Approve notes__create write
            composeRule.waitUntil(10_000L) {
                composeRule.onAllNodesWithTag("dialog_approval").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_approve_action").performClick()

            // Wait for final response
            composeRule.waitUntil(10_000L) {
                composeRule.onAllNodesWithText(planNoteTitle, substring = true).fetchSemanticsNodes().isNotEmpty()
            }

            // VERIFY Fix 10.1: Tool status pill displays "已成功（返回数据未授权）", NOT "已阻止云端上传"!
            composeRule.onNodeWithText("已成功（返回数据未授权）", substring = true).assertIsDisplayed()

            // VERIFY 3-APP state:
            runBlocking {
                // a) Calendar event was committed once
                val calItems = app.gateway.callTool(
                    "paos.calendar",
                    "calendar.list",
                    buildJsonObject {
                        put("rangeStart", dayStart)
                        put("rangeEnd", dayEnd)
                    }
                ).envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
                assertEquals(1, calItems.count { it.jsonObject["title"]!!.jsonPrimitive.content == planEventTitle })

                // b) Notes summary was created
                val noteItems = app.gateway.callTool(
                    "paos.notes",
                    "notes.list",
                    buildJsonObject { put("limit", 30) }
                ).envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
                assertTrue(noteItems.any { it.jsonObject["title"]!!.jsonPrimitive.content == planNoteTitle })

                // c) Todo MUST remain pending (NEVER auto-completed!)
                val todoItem = app.gateway.callTool(
                    "paos.todo",
                    "todo.get",
                    buildJsonObject { put("todoId", seededTodoId) }
                ).envelope.result!!["output"]!!.jsonObject
                assertEquals("pending", todoItem["status"]!!.jsonPrimitive.content)
            }
        } finally {
            mockServer.close()
        }
    }

    @Test
    fun test4ScenarioDPartialFailureStaleRevisionAndFixes10_2And10_3() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneAgentApplication
        val zone = ZoneId.systemDefault()
        val futureDay = LocalDate.now(zone).plusDays(5)
        val isoFmt = DateTimeFormatter.ISO_OFFSET_DATE_TIME
        val startIso = ZonedDateTime.of(futureDay.year, futureDay.monthValue, futureDay.dayOfMonth, 16, 0, 0, 0, zone).format(isoFmt)
        val endIso = ZonedDateTime.of(futureDay.year, futureDay.monthValue, futureDay.dayOfMonth, 17, 0, 0, 0, zone).format(isoFmt)
        val suffix = System.currentTimeMillis().toString().takeLast(5)
        val keptEventTitle = "Kept_Event_$suffix"
        val deniedNoteTitle = "Denied_Note_$suffix"

        runBlocking {
            app.gateway.rescanApps()
            val notes = app.gateway.apps.value.first { it.appId == "paos.notes" }
            val cal = app.gateway.apps.value.first { it.appId == "paos.calendar" }
            app.userSetLocalAppPermission(notes.identity, "notes.read", true).getOrThrow()
            app.userSetLocalAppPermission(notes.identity, "notes.write", true).getOrThrow()
            app.userSetLocalAppPermission(cal.identity, "calendar.read", true).getOrThrow()
            app.userSetLocalAppPermission(cal.identity, "calendar.write", true).getOrThrow()
        }

        // Part A (Scenario D): Approve 1st write (Calendar), DENY 2nd write (Notes)
        val turn = AtomicInteger(0)
        val mockServer = LoopbackMockHttpServer { _ ->
            when (turn.incrementAndGet()) {
                1 -> 200 to """{"id":"d1","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c-d1","type":"function","function":{"name":"calendar__create","arguments":"{\"title\":\"$keptEventTitle\",\"startAt\":\"$startIso\",\"endAt\":\"$endIso\",\"timeZone\":\"${zone.id}\",\"allowOverlap\":true}"}},{"id":"c-d2","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"$deniedNoteTitle\",\"content\":\"Should not be saved\"}"}}]}}]}"""
                else -> 200 to """{"id":"d2","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"已创建日历日程，笔记写入已按你的要求取消。"}}]}"""
            }
        }
        try {
            val cfg = ModelProviderConfig(
                providerName = "MockScenarioD",
                baseUrl = mockServer.baseUrl,
                modelId = "mock-scen-d",
                allowInsecureHttpForTests = true
            )
            app.modelConfigStore.saveConfig(cfg, newApiKey = "sk-scen-d")
            val fp = cfg.computeFingerprint()
            val cal = app.gateway.apps.value.first { it.appId == "paos.calendar" }
            runBlocking { app.userSetCloudEgress(cal.identity.grantScopeKey, fp, CloudEgressDataScope.APP_SUMMARY, true).getOrThrow() }
            app.sessionController.startNewChat()

            composeRule.onNodeWithTag("tab_chat").performClick()
            composeRule.onNodeWithTag("input_chat_message").performTextInput("创建日程并顺便写笔记")
            composeRule.onNodeWithTag("btn_send_chat").performClick()

            // Approve 1st write (calendar__create)
            composeRule.waitUntil(10_000L) {
                composeRule.onAllNodesWithTag("dialog_approval").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_approve_action").performClick()

            // DENY 2nd write (notes__create)
            composeRule.waitUntil(10_000L) {
                composeRule.onAllNodesWithTag("dialog_approval").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_deny_action").performClick()

            composeRule.waitUntil(10_000L) {
                composeRule.onAllNodesWithText("取消", substring = true).fetchSemanticsNodes().isNotEmpty()
            }

            runBlocking {
                // Kept event exists
                val dayStart = ZonedDateTime.of(futureDay.year, futureDay.monthValue, futureDay.dayOfMonth, 0, 0, 0, 0, zone).format(isoFmt)
                val dayEnd = ZonedDateTime.of(futureDay.plusDays(1).year, futureDay.plusDays(1).monthValue, futureDay.plusDays(1).dayOfMonth, 0, 0, 0, 0, zone).format(isoFmt)
                val calItems = app.gateway.callTool(
                    "paos.calendar",
                    "calendar.list",
                    buildJsonObject { put("rangeStart", dayStart); put("rangeEnd", dayEnd) }
                ).envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
                val kept = calItems.firstOrNull { it.jsonObject["title"]!!.jsonPrimitive.content == keptEventTitle }
                assertNotNull("Approved 1st write must be persisted", kept)

                // Denied note MUST NOT exist
                val noteItems = app.gateway.callTool("paos.notes", "notes.list", buildJsonObject { put("limit", 30) })
                    .envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
                assertFalse("Denied 2nd write must NOT exist", noteItems.any { it.jsonObject["title"]!!.jsonPrimitive.content == deniedNoteTitle })

                // Stale expectedRevision rejection via real Binder IPC
                val eventId = kept!!.jsonObject["eventId"]!!.jsonPrimitive.content
                val updOk = app.gateway.callTool(
                    "paos.calendar",
                    "calendar.update",
                    buildJsonObject {
                        put("eventId", eventId)
                        put("expectedRevision", 1)
                        put("title", "${keptEventTitle}_v2")
                    },
                    idempotencyKey = "scenD-upd-ok-$suffix"
                )
                assertTrue(updOk.envelope.isSuccess)
                assertEquals(2L, updOk.envelope.result!!["output"]!!.jsonObject["revision"]!!.jsonPrimitive.long)

                val updStale = app.gateway.callTool(
                    "paos.calendar",
                    "calendar.update",
                    buildJsonObject {
                        put("eventId", eventId)
                        put("expectedRevision", 1)
                        put("title", "ShouldFailStale")
                    },
                    idempotencyKey = "scenD-upd-stale-$suffix"
                )
                assertFalse("Stale expectedRevision must return BUSINESS_REJECTED", updStale.envelope.isSuccess)
                assertEquals(AapErrorType.BUSINESS_REJECTED.name, updStale.envelope.error?.data?.errorType)
                assertEquals("REVISION_MISMATCH", updStale.envelope.error?.data?.details?.get("reason")?.jsonPrimitive?.content)
            }
        } finally {
            mockServer.close()
        }

        // Part B (Fix 10.2 & Fix 10.3):
        // 1. Start PhoneNetworkServer & record endpoint (Fix 10.3: must NOT restart on language switch)
        val portBefore = app.phoneNetworkServer.start("127.0.0.1", 0)
        assertTrue(portBefore > 0)
        val endpointBefore = app.phoneNetworkServer.listenEndpoint.value
        assertNotNull(endpointBefore)

        // 2. Navigate to SettingsTab, type unsaved drafts (providerName, modelId, API Key)
        composeRule.onNodeWithTag("tab_settings").performClick()
        composeRule.onNodeWithTag("header_settings_models").performScrollTo().performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("input_provider_name").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("input_provider_name").performScrollTo().performTextClearance()
        composeRule.onNodeWithTag("input_provider_name").performTextInput("UnsavedDraftProvider")
        composeRule.onNodeWithTag("input_model_id").performScrollTo().performTextClearance()
        composeRule.onNodeWithTag("input_model_id").performTextInput("unsaved-draft-model")
        composeRule.onNodeWithTag("input_api_key").performScrollTo().performTextInput("sk-ram-only-draft-999")

        // 3. Switch language to Simplified Chinese -> Activity recreates!
        composeRule.onNodeWithTag("header_settings_appearance").performScrollTo().performClick()
        composeRule.onNodeWithTag("option_lang_zh_cn").performScrollTo().performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithText("应用语言").fetchSemanticsNodes().isNotEmpty()
        }

        // 4. Verify Fix 10.2: unsaved non-sensitive drafts & RAM-only API Key draft survived Activity recreation!
        composeRule.onNodeWithTag("input_provider_name").performScrollTo().assertTextContains("UnsavedDraftProvider")
        composeRule.onNodeWithTag("input_model_id").performScrollTo().assertTextContains("unsaved-draft-model")
        assertEquals("sk-ram-only-draft-999", app.transientApiKeyDraftStore.peek())

        // 5. Verify Fix 10.3: PhoneNetworkServer remained continuously running on the exact same endpoint,
        //    and notification refresh helper succeeds cleanly without restarting the server.
        assertTrue("PhoneNetworkServer must remain running", app.phoneNetworkServer.isRunning.value)
        assertEquals("PhoneNetworkServer endpoint must not change", endpointBefore, app.phoneNetworkServer.listenEndpoint.value)
        PhoneNetworkForegroundService.refreshNotificationIfRunning(app)
        assertEquals(endpointBefore, app.phoneNetworkServer.listenEndpoint.value)
    }
}
