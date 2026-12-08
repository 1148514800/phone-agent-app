package com.paos.phoneagent

import android.database.sqlite.SQLiteDatabase
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.PersistedPendingWriteSummary
import com.paos.locale.AppLanguageOption
import com.paos.locale.AppLocaleManager
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.session.storage.SessionDatabase
import com.paos.phoneagent.ui.MainActivity
import com.paos.phoneagent.voice.SpeechRecognitionEngine
import com.paos.phoneagent.voice.VoiceNoticeCode
import com.paos.phoneagent.voice.VoiceRecognitionBackend
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3.4 Comprehensive Android E2E Suite (Real SSE Streaming Mock HTTP + Real Binder IPC
 * across Phone Agent, PAOS Notes, PAOS Todo, PAOS Calendar + Real Encrypted Room Session DB):
 *
 * - Test 1 (Section 8.1): Strict 3-APP Joint Planning over real SSE streaming:
 *   Reads real Note body (`notes.get`), queries 2 pending Todos of different priorities, queries existing Calendar event,
 *   creates 2 non-overlapping Calendar events with `allowOverlap=false`, saves summary Note, leaves Todos untouched,
 *   verifies real tool payloads & DB states, and renders streamed Markdown + collapsible tool steps card.
 * - Test 2 (Sections 2 & 6): BUSINESS_REJECTED + Cloud Egress Denied never claims write success + zero DB write;
 *   encrypted local history in `paos_sessions.db` contains ZERO plaintext private text or API Key;
 *   history rename, read-only open (zero auto model call), and delete NEVER clears PendingWriteJournal.
 * - Test 3 (Section 7): Voice input permission denied, unavailable service graceful degradation,
 *   on-device transcript fills composer WITHOUT auto-sending, and cancel resets cleanly.
 */
@RunWith(AndroidJUnit4::class)
class Phase34SessionHistoryStreamingAndVoiceE2eTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @After
    fun cleanup() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneAgentApplication
        app.testSpeechEngineOverride = null
        app.testVoicePermissionOverride = null
        app.pendingWriteJournal.clear()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            AppLocaleManager.applyOption(AppLanguageOption.FOLLOW_SYSTEM)
        }
    }

    @Test
    fun test1StrictTriAppJointPlanningOverRealSseStreamingVerifiesToolOutputsAndDatabases() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneAgentApplication
        val zone = ZoneId.systemDefault()
        val planDate = LocalDate.now(zone).plusDays(7)
        val isoFmt = DateTimeFormatter.ISO_OFFSET_DATE_TIME
        val dayStart = ZonedDateTime.of(planDate.year, planDate.monthValue, planDate.dayOfMonth, 0, 0, 0, 0, zone).format(isoFmt)
        val dayEnd = ZonedDateTime.of(planDate.plusDays(1).year, planDate.plusDays(1).monthValue, planDate.plusDays(1).dayOfMonth, 0, 0, 0, 0, zone).format(isoFmt)

        val existStart = ZonedDateTime.of(planDate.year, planDate.monthValue, planDate.dayOfMonth, 10, 0, 0, 0, zone).format(isoFmt)
        val existEnd = ZonedDateTime.of(planDate.year, planDate.monthValue, planDate.dayOfMonth, 11, 0, 0, 0, zone).format(isoFmt)
        val slot1Start = ZonedDateTime.of(planDate.year, planDate.monthValue, planDate.dayOfMonth, 11, 0, 0, 0, zone).format(isoFmt)
        val slot1End = ZonedDateTime.of(planDate.year, planDate.monthValue, planDate.dayOfMonth, 12, 0, 0, 0, zone).format(isoFmt)
        val slot2Start = ZonedDateTime.of(planDate.year, planDate.monthValue, planDate.dayOfMonth, 14, 0, 0, 0, zone).format(isoFmt)
        val slot2End = ZonedDateTime.of(planDate.year, planDate.monthValue, planDate.dayOfMonth, 15, 0, 0, 0, zone).format(isoFmt)

        val suffix = System.currentTimeMillis().toString().takeLast(5)
        val projectNoteTitle = "Project_Alpha_Brief_$suffix"
        val projectNoteSecretBody = "PROJECT_ALPHA_BODY_MILESTONE_SHIP_V044_$suffix"
        val highTodoTitle = "Alpha_High_Priority_Design_$suffix"
        val lowTodoTitle = "Alpha_Low_Priority_Cleanup_$suffix"
        val existingCalTitle = "Alpha_Existing_Sync_$suffix"
        val newCal1Title = "Alpha_DeepWork_High_$suffix"
        val newCal2Title = "Alpha_Review_Low_$suffix"
        val summaryNoteTitle = "Alpha_Joint_Plan_Summary_$suffix"

        var seededNoteId = ""
        var highTodoId = ""
        var lowTodoId = ""

        runBlocking {
            app.gateway.rescanApps()
            val notes = app.gateway.apps.value.first { it.appId == "paos.notes" }
            val todo = app.gateway.apps.value.first { it.appId == "paos.todo" }
            val cal = app.gateway.apps.value.first { it.appId == "paos.calendar" }
            app.gateway.permissionStore.grant(notes.identity, "notes.read")
            app.gateway.permissionStore.grant(notes.identity, "notes.write")
            app.gateway.permissionStore.grant(todo.identity, "todo.read")
            app.gateway.permissionStore.grant(todo.identity, "todo.write")
            app.gateway.permissionStore.grant(cal.identity, "calendar.read")
            app.gateway.permissionStore.grant(cal.identity, "calendar.write")

            val nRes = app.gateway.callTool(
                "paos.notes",
                "notes.create",
                buildJsonObject { put("title", projectNoteTitle); put("content", projectNoteSecretBody) },
                idempotencyKey = "p34-seed-note-$suffix"
            )
            assertTrue(nRes.envelope.isSuccess)
            seededNoteId = nRes.envelope.result!!["output"]!!.jsonObject["noteId"]!!.jsonPrimitive.content

            val tHigh = app.gateway.callTool(
                "paos.todo",
                "todo.create",
                buildJsonObject { put("title", highTodoTitle); put("priority", "high") },
                idempotencyKey = "p34-seed-thigh-$suffix"
            )
            assertTrue(tHigh.envelope.isSuccess)
            highTodoId = tHigh.envelope.result!!["output"]!!.jsonObject["todoId"]!!.jsonPrimitive.content

            val tLow = app.gateway.callTool(
                "paos.todo",
                "todo.create",
                buildJsonObject { put("title", lowTodoTitle); put("priority", "low") },
                idempotencyKey = "p34-seed-tlow-$suffix"
            )
            assertTrue(tLow.envelope.isSuccess)
            lowTodoId = tLow.envelope.result!!["output"]!!.jsonObject["todoId"]!!.jsonPrimitive.content

            val cExist = app.gateway.callTool(
                "paos.calendar",
                "calendar.create",
                buildJsonObject {
                    put("title", existingCalTitle)
                    put("startAt", existStart)
                    put("endAt", existEnd)
                    put("timeZone", zone.id)
                    put("allowOverlap", true)
                },
                idempotencyKey = "p34-seed-cal-$suffix"
            )
            assertTrue(cExist.envelope.isSuccess)
        }

        val verifiedRealNoteBodyInModel = AtomicBoolean(false)
        val verifiedBothTodosInModel = AtomicBoolean(false)
        val verifiedExistingCalInModel = AtomicBoolean(false)
        val turn = AtomicInteger(0)

        fun sseToolCalls(vararg chunks: String): String =
            chunks.joinToString("\n\n") { "data: $it" } + "\n\ndata: [DONE]\n\n"

        val mockServer = LoopbackMockHttpServer { req ->
            when (turn.incrementAndGet()) {
                1 -> 200 to sseToolCalls(
                    """{"id":"s1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"p34-n-list","type":"function","function":{"name":"notes__list","arguments":"{\"limit\":20}"}}]},"finish_reason":null}]}""",
                    """{"id":"s1","choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":"p34-t-list","type":"function","function":{"name":"todo__list","arguments":"{\"status\":\"pending\",\"limit\":20}"}}]},"finish_reason":null}]}""",
                    """{"id":"s1","choices":[{"index":0,"delta":{"tool_calls":[{"index":2,"id":"p34-c-list","type":"function","function":{"name":"calendar__list","arguments":"{\"rangeStart\":\"$dayStart\",\"rangeEnd\":\"$dayEnd\"}"}}]},"finish_reason":"tool_calls"}]}"""
                )
                2 -> {
                    // Verify real tool responses reached the model!
                    if (req.body.contains(highTodoTitle) && req.body.contains(lowTodoTitle)) {
                        verifiedBothTodosInModel.set(true)
                    }
                    if (req.body.contains(existingCalTitle)) {
                        verifiedExistingCalInModel.set(true)
                    }
                    // Now read full note body via notes__get!
                    200 to sseToolCalls(
                        """{"id":"s2","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"p34-n-get","type":"function","function":{"name":"notes__get","arguments":"{\"noteId\":\"$seededNoteId\"}"}}]},"finish_reason":"tool_calls"}]}"""
                    )
                }
                3 -> {
                    // Verify actual Note body content was retrieved via notes__get!
                    if (req.body.contains(projectNoteSecretBody)) {
                        verifiedRealNoteBodyInModel.set(true)
                    }
                    // Create TWO new non-overlapping Calendar events with allowOverlap=false + summary Note!
                    200 to sseToolCalls(
                        """{"id":"s3","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"p34-c-1","type":"function","function":{"name":"calendar__create","arguments":"{\"title\":\"$newCal1Title\",\"startAt\":\"$slot1Start\",\"endAt\":\"$slot1End\",\"timeZone\":\"${zone.id}\",\"allowOverlap\":false}"}}]},"finish_reason":null}]}""",
                        """{"id":"s3","choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":"p34-c-2","type":"function","function":{"name":"calendar__create","arguments":"{\"title\":\"$newCal2Title\",\"startAt\":\"$slot2Start\",\"endAt\":\"$slot2End\",\"timeZone\":\"${zone.id}\",\"allowOverlap\":false}"}}]},"finish_reason":null}]}""",
                        """{"id":"s3","choices":[{"index":0,"delta":{"tool_calls":[{"index":2,"id":"p34-n-sum","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"$summaryNoteTitle\",\"content\":\"Scheduled $newCal1Title (11:00-12:00) and $newCal2Title (14:00-15:00) around $existingCalTitle.\"}"}}]},"finish_reason":"tool_calls"}]}"""
                    )
                }
                else -> {
                    // Stream incremental Markdown reply (heading + list + table) while suppressing hidden reasoning_content!
                    200 to sseToolCalls(
                        """{"id":"s4","choices":[{"index":0,"delta":{"reasoning_content":"DO_NOT_SHOW_REASONING"},"finish_reason":null}]}""",
                        """{"id":"s4","choices":[{"index":0,"delta":{"content":"# 联合日程规划完成\n\n"},"finish_reason":null}]}""",
                        """{"id":"s4","choices":[{"index":0,"delta":{"content":"- 已读取项目笔记并安排两项无冲突日程\n| 日程 | 时间 |\n| --- | --- |\n| $newCal1Title | 11:00–12:00 |\n| $newCal2Title | 14:00–15:00 |"},"finish_reason":"stop"}]}"""
                    )
                }
            }
        }

        try {
            val cfg = ModelProviderConfig(
                providerName = "MockStreamP34",
                baseUrl = mockServer.baseUrl,
                modelId = "mock-stream-triapp",
                allowInsecureHttpForTests = true,
                streamingEnabled = true
            )
            app.modelConfigStore.saveConfig(cfg, newApiKey = "sk-p34-triapp-secret")
            val fp = cfg.computeFingerprint()
            val notes = app.gateway.apps.value.first { it.appId == "paos.notes" }
            val todo = app.gateway.apps.value.first { it.appId == "paos.todo" }
            val cal = app.gateway.apps.value.first { it.appId == "paos.calendar" }
            app.cloudEgressStore.revokeAll()
            listOf(notes, todo, cal).forEach { a ->
                app.cloudEgressStore.grant(a.identity.grantScopeKey, fp, CloudEgressDataScope.PRIVATE_CONTENT)
                app.cloudEgressStore.grant(a.identity.grantScopeKey, fp, CloudEgressDataScope.APP_SUMMARY)
            }
            app.sessionController.startNewChat()

            composeRule.onNodeWithTag("tab_chat").performClick()
            composeRule.onNodeWithTag("input_chat_message").performTextInput("结合项目笔记、待办和日程帮我安排下周无冲突计划")
            composeRule.onNodeWithTag("btn_send_chat").performClick()

            // Approve 3 writes sequentially: calendar__create #1, calendar__create #2, notes__create summary
            repeat(3) {
                composeRule.waitUntil(10_000L) {
                    composeRule.onAllNodesWithTag("dialog_approval").fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.onNodeWithTag("btn_approve_action").performClick()
            }

            composeRule.waitUntil(10_000L) {
                composeRule.onAllNodesWithText("联合日程规划完成", substring = true).fetchSemanticsNodes().isNotEmpty()
            }

            // 1. Verify Mock model genuinely observed real tool outputs (notes.get body, both todos, existing calendar)
            assertTrue("Model must have received real note body from notes.get", verifiedRealNoteBodyInModel.get())
            assertTrue("Model must have received both priority todos", verifiedBothTodosInModel.get())
            assertTrue("Model must have received existing calendar event", verifiedExistingCalInModel.get())
            assertTrue("Hidden reasoning_content must NOT be rendered", composeRule.onAllNodesWithText("DO_NOT_SHOW_REASONING", substring = true).fetchSemanticsNodes().isEmpty())

            // 2. Verify real databases across all 3 APPs!
            runBlocking {
                val calItems = app.gateway.callTool(
                    "paos.calendar",
                    "calendar.list",
                    buildJsonObject { put("rangeStart", dayStart); put("rangeEnd", dayEnd) }
                ).envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
                val our3 = calItems.map { it.jsonObject }.filter {
                    val t = it["title"]!!.jsonPrimitive.content
                    t == existingCalTitle || t == newCal1Title || t == newCal2Title
                }
                assertEquals("All 3 events (existing + 2 new) must exist in Calendar DB", 3, our3.size)
                // Pairwise zero overlap check using half-open [start, end)
                val intervals = our3.map {
                    Instant.parse(ZonedDateTime.parse(it["startAt"]!!.jsonPrimitive.content).toInstant().toString()).toEpochMilli() to
                        Instant.parse(ZonedDateTime.parse(it["endAt"]!!.jsonPrimitive.content).toInstant().toString()).toEpochMilli()
                }
                for (i in intervals.indices) {
                    for (j in i + 1 until intervals.size) {
                        val (s1, e1) = intervals[i]
                        val (s2, e2) = intervals[j]
                        assertFalse("Events must have ZERO overlap", s1 < e2 && s2 < e1)
                    }
                }

                // Summary note persisted
                val noteItems = app.gateway.callTool("paos.notes", "notes.list", buildJsonObject { put("limit", 40) })
                    .envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
                assertTrue(noteItems.any { it.jsonObject["title"]!!.jsonPrimitive.content == summaryNoteTitle })

                // Both todos MUST remain pending (NEVER auto-completed!)
                val highStatus = app.gateway.callTool("paos.todo", "todo.get", buildJsonObject { put("todoId", highTodoId) })
                    .envelope.result!!["output"]!!.jsonObject["status"]!!.jsonPrimitive.content
                val lowStatus = app.gateway.callTool("paos.todo", "todo.get", buildJsonObject { put("todoId", lowTodoId) })
                    .envelope.result!!["output"]!!.jsonObject["status"]!!.jsonPrimitive.content
                assertEquals("pending", highStatus)
                assertEquals("pending", lowStatus)
            }
        } finally {
            mockServer.close()
        }
    }

    @Test
    fun test2BusinessRejectedWithDeniedEgressEncryptedSqliteAuditHistoryLifecycleAndJournalIsolation() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneAgentApplication
        val zone = ZoneId.systemDefault()
        val conflictDay = LocalDate.now(zone).plusDays(9)
        val isoFmt = DateTimeFormatter.ISO_OFFSET_DATE_TIME
        val slotStart = ZonedDateTime.of(conflictDay.year, conflictDay.monthValue, conflictDay.dayOfMonth, 15, 0, 0, 0, zone).format(isoFmt)
        val slotEnd = ZonedDateTime.of(conflictDay.year, conflictDay.monthValue, conflictDay.dayOfMonth, 16, 0, 0, 0, zone).format(isoFmt)
        val dayStart = ZonedDateTime.of(conflictDay.year, conflictDay.monthValue, conflictDay.dayOfMonth, 0, 0, 0, 0, zone).format(isoFmt)
        val dayEnd = ZonedDateTime.of(conflictDay.plusDays(1).year, conflictDay.plusDays(1).monthValue, conflictDay.plusDays(1).dayOfMonth, 0, 0, 0, 0, zone).format(isoFmt)

        val suffix = System.currentTimeMillis().toString().takeLast(5)
        val uniqueUserSecret = "PRIVATE_CHAT_BODY_SECRET_TOKEN_$suffix"
        val blockingTitle = "Blocking_Slot_$suffix"
        val rejectedTitle = "Should_Not_Be_Created_$suffix"

        runBlocking {
            app.gateway.rescanApps()
            val cal = app.gateway.apps.value.first { it.appId == "paos.calendar" }
            app.gateway.permissionStore.grant(cal.identity, "calendar.read")
            app.gateway.permissionStore.grant(cal.identity, "calendar.write")
            val seed = app.gateway.callTool(
                "paos.calendar",
                "calendar.create",
                buildJsonObject {
                    put("title", blockingTitle)
                    put("startAt", slotStart)
                    put("endAt", slotEnd)
                    put("timeZone", zone.id)
                    put("allowOverlap", true)
                },
                idempotencyKey = "p34-block-seed-$suffix"
            )
            assertTrue(seed.envelope.isSuccess)
        }

        // Switch to Simplified Chinese to verify localized BUSINESS_REJECTED label ("业务拒绝（未写入）")
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            AppLocaleManager.applyOption(AppLanguageOption.SIMPLIFIED_CHINESE)
        }
        composeRule.waitUntil(5_000L) {
            runCatching { composeRule.onAllNodesWithText("聊天").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
        }

        val turn = AtomicInteger(0)
        val mockServer = LoopbackMockHttpServer { _ ->
            when (turn.incrementAndGet()) {
                1 -> 200 to """{"id":"b1","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"p34-biz-1","type":"function","function":{"name":"calendar__create","arguments":"{\"title\":\"$rejectedTitle\",\"startAt\":\"$slotStart\",\"endAt\":\"$slotEnd\",\"timeZone\":\"${zone.id}\",\"allowOverlap\":false}"}}]}}]}"""
                else -> 200 to """{"id":"b2","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"由于时间冲突，本次日程未写入，请更换其他时间。"}}]}"""
            }
        }
        try {
            val apiKeySecret = "sk-p34-enc-audit-secret-$suffix"
            val cfg = ModelProviderConfig(
                providerName = "MockBizP34",
                baseUrl = mockServer.baseUrl,
                modelId = "mock-biz-reject",
                allowInsecureHttpForTests = true,
                streamingEnabled = false
            )
            app.modelConfigStore.saveConfig(cfg, newApiKey = apiKeySecret)
            app.cloudEgressStore.revokeAll()
            app.sessionController.startNewChat()

            composeRule.onNodeWithTag("tab_chat").performClick()
            composeRule.onNodeWithTag("input_chat_message").performTextInput("预约 $uniqueUserSecret")
            composeRule.onNodeWithTag("btn_send_chat").performClick()

            // 1. Approve calendar__create -> Calendar throws BUSINESS_REJECTED (zero DB write!)
            composeRule.waitUntil(10_000L) {
                composeRule.onAllNodesWithTag("dialog_approval").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_approve_action").performClick()

            // 2. DENY cloud egress for structured conflict metadata -> MUST STILL show "业务拒绝（未写入）", NEVER success!
            composeRule.waitUntil(10_000L) {
                composeRule.onAllNodesWithTag("dialog_egress").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_egress_deny").performClick()

            composeRule.waitUntil(10_000L) {
                composeRule.onAllNodesWithText("本次日程未写入", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("业务拒绝（未写入）", substring = true).assertIsDisplayed()
            assertTrue(
                "Must NEVER mislabel BUSINESS_REJECTED as SUCCESS_EGRESS_DENIED",
                composeRule.onAllNodesWithText("已成功（返回数据未授权）", substring = true).fetchSemanticsNodes().isEmpty()
            )

            // Confirm ZERO row created in Calendar DB
            runBlocking {
                val items = app.gateway.callTool(
                    "paos.calendar",
                    "calendar.list",
                    buildJsonObject { put("rangeStart", dayStart); put("rangeEnd", dayEnd) }
                ).envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
                assertFalse(items.any { it.jsonObject["title"]!!.jsonPrimitive.content == rejectedTitle })
            }

            // 3. RAW SQLITE ENCRYPTION AUDIT: paos_sessions.db must contain ZERO plaintext message body or API Key!
            val activeConvId = app.sessionController.activeConversationId.value
            assertNotNull("Active conversation must be persisted", activeConvId)
            val dbFile = app.getDatabasePath(SessionDatabase.DB_NAME)
            assertTrue("Session SQLite DB must exist", dbFile.exists())
            SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { rawDb ->
                rawDb.rawQuery("SELECT encryptedContent FROM chat_messages", null).use { c ->
                    var rows = 0
                    while (c.moveToNext()) {
                        rows += 1
                        val stored = c.getString(0)
                        assertTrue("Stored message must carry enc:v1: ciphertext prefix", stored.startsWith("enc:v1:"))
                        assertFalse("Plaintext private message MUST NOT exist in SQLite", stored.contains(uniqueUserSecret))
                        assertFalse("API Key MUST NOT exist in SQLite", stored.contains(apiKeySecret))
                    }
                    assertTrue("Expected at least 2 persisted encrypted messages", rows >= 2)
                }
            }

            // 4. History lifecycle: rename, open read-only (zero extra model calls!), delete preserves PendingWriteJournal!
            val reqCountBeforeHistory = mockServer.capturedRequests.size
            val renamedTitle = "已重命名会话_$suffix"

            composeRule.onNodeWithTag("btn_chat_history").performClick()
            composeRule.waitUntil(5_000L) {
                composeRule.onAllNodesWithTag("dialog_chat_history").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_rename_conv_$activeConvId").performClick()
            composeRule.waitUntil(5_000L) {
                composeRule.onAllNodesWithTag("dialog_rename_conversation").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("input_rename_title").performTextClearance()
            composeRule.onNodeWithTag("input_rename_title").performTextInput(renamedTitle)
            composeRule.onNodeWithTag("btn_confirm_rename").performClick()

            composeRule.waitUntil(5_000L) {
                composeRule.onAllNodesWithText(renamedTitle).fetchSemanticsNodes().isNotEmpty()
            }
            // Open conversation in read-only mode
            composeRule.onNodeWithTag("item_conv_$activeConvId").performClick()
            composeRule.waitUntil(5_000L) {
                composeRule.onAllNodesWithTag("banner_readonly_history").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals("Opening historical conversation must NOT trigger any model call", reqCountBeforeHistory, mockServer.capturedRequests.size)

            // Save a global PendingWriteJournal entry, then delete the conversation -> journal MUST survive!
            val sentinelOp = PersistedPendingWriteSummary(
                operationId = "wop-sentinel-$suffix",
                appId = "paos.calendar",
                appName = "PAOS Calendar",
                aapToolName = "calendar.create",
                argumentKeys = listOf("title"),
                idempotencyKey = "idem-sentinel-$suffix",
                state = "OUTCOME_UNKNOWN",
                timestampIso = Instant.now().toString()
            )
            assertTrue(app.pendingWriteJournal.save(sentinelOp))

            composeRule.onNodeWithTag("btn_chat_history").performClick()
            composeRule.waitUntil(5_000L) {
                composeRule.onAllNodesWithTag("btn_delete_conv_$activeConvId").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_delete_conv_$activeConvId").performClick()
            composeRule.onNodeWithTag("btn_history_close").performClick()

            assertNotNull("Deleting conversation MUST NEVER clear global PendingWriteJournal!", app.pendingWriteJournal.load())
            assertEquals(sentinelOp.operationId, app.pendingWriteJournal.load()!!.operationId)
        } finally {
            mockServer.close()
        }
    }

    @Test
    fun test3VoiceInputPermissionDeniedUnavailableFillWithoutAutoSendAndCancel() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneAgentApplication
        var currentBackend = VoiceRecognitionBackend.ON_DEVICE
        var finalCallback: ((String) -> Unit)? = null

        app.testSpeechEngineOverride = object : SpeechRecognitionEngine {
            override fun detectBackend() = currentBackend
            override fun startListening(
                languageTag: String,
                preferOnDevice: Boolean,
                onReady: () -> Unit,
                onPartial: (String) -> Unit,
                onFinalResult: (String) -> Unit,
                onError: (VoiceNoticeCode) -> Unit
            ) {
                finalCallback = onFinalResult
                onReady()
                onPartial("识别中草稿")
            }
            override fun stopListening() {
                finalCallback?.invoke("明天九点开项目会")
            }
            override fun cancel() = Unit
            override fun release() = Unit
        }

        // Navigate away & back so ChatHomeTab picks up testSpeechEngineOverride cleanly
        composeRule.onNodeWithTag("tab_settings").performClick()
        composeRule.onNodeWithTag("tab_chat").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("btn_voice_input").fetchSemanticsNodes().isNotEmpty()
        }

        // 1. Permission denied -> notice shown
        app.testVoicePermissionOverride = false
        composeRule.onNodeWithTag("btn_voice_input").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("bar_voice_notice").fetchSemanticsNodes().isNotEmpty()
        }

        // 2. Service unavailable -> graceful fallback notice
        app.testVoicePermissionOverride = true
        currentBackend = VoiceRecognitionBackend.UNAVAILABLE
        composeRule.onNodeWithTag("btn_voice_input").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("bar_voice_notice").fetchSemanticsNodes().isNotEmpty()
        }

        // 3. On-device recognition -> fills composer input WITHOUT auto-sending!
        currentBackend = VoiceRecognitionBackend.ON_DEVICE
        val msgsBefore = app.sessionController.messages.value.size
        composeRule.onNodeWithTag("btn_voice_input").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("bar_voice_listening").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("btn_voice_done").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("bar_voice_listening").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithTag("input_chat_message").assertTextContains("明天九点开项目会")
        assertEquals("Voice transcript MUST NOT auto-send messages!", msgsBefore, app.sessionController.messages.value.size)

        // 4. Cancel listening -> cleanly returns to idle
        composeRule.onNodeWithTag("btn_voice_input").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("bar_voice_listening").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("btn_voice_cancel").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("bar_voice_listening").fetchSemanticsNodes().isEmpty()
        }
    }
}
