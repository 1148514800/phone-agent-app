package com.paos.phoneagent

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.RunState
import com.paos.agent.core.autonomous.AutonomousTaskCheckpoint
import com.paos.agent.core.autonomous.BudgetUsageSnapshot
import com.paos.agent.core.autonomous.GoalVerificationStatus
import com.paos.agent.core.autonomous.PlanStep
import com.paos.agent.core.autonomous.PlanStepStatus
import com.paos.agent.core.autonomous.TaskEvidenceRef
import com.paos.agent.core.autonomous.TaskExecutionPath
import com.paos.agent.core.autonomous.TaskPlan
import com.paos.locale.AppLanguageOption
import com.paos.locale.AppLocaleManager
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.session.storage.AndroidKeystoreChatCipher
import com.paos.phoneagent.session.storage.SessionDatabase
import com.paos.phoneagent.session.storage.SessionRepository
import com.paos.phoneagent.ui.ExecutionAuthorityLevel
import com.paos.phoneagent.ui.MainActivity
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.io.FileOutputStream
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Phase 3.9 End-to-End Android Instrumentation Acceptance Suite (Phone Agent v0.4.9 / versionCode=19).
 *
 * Tests real multi-APK Binder IPC (Notes, Todo, Calendar), real Compose Plan Card UI (zh-CN + en +
 * Simple Mode collapse), real Dynamic Replanning on Calendar conflict without duplicate writes,
 * real Room v3->v4 encrypted checkpoint migration/storage, and explicit safe checkpoint recovery.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class Phase39AutonomousAgentE2eTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private fun app(): PhoneAgentApplication =
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneAgentApplication

    private fun saveScreenshot(name: String) {
        val dir = File(app().getExternalFilesDir(null), "p39_shots").apply { mkdirs() }
        val target = File(dir, "$name.png")
        val bmp = composeRule.onRoot().captureToImage().asAndroidBitmap()
        FileOutputStream(target).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 95, out)
        }
        Log.i("PAOS_PHASE39_E2E", "Saved screenshot: ${target.absolutePath} (${target.length()} bytes)")
    }

    private fun grantTriAppPermissionsAndEgress(fp: String) {
        val a = app()
        runBlocking {
            a.onboardingStore.markCompleted()
            a.themeSettingsStore.setSimpleMode(false)
            a.changeExecutionAuthorityLevel(ExecutionAuthorityLevel.STANDARD).getOrThrow()
            a.localModelSettingsStore.saveConfig(a.localModelSettingsStore.loadConfig().copy(routingMode = ModelRoutingMode.CLOUD))
            a.modelRoutingPolicy.update(routingMode = ModelRoutingMode.CLOUD)

            var apps = a.gateway.rescanApps()
            if (apps.size < 3) {
                kotlinx.coroutines.delay(800L)
                apps = a.gateway.rescanApps()
            }
            val notes = apps.first { it.appId == "paos.notes" }
            val todo = apps.first { it.appId == "paos.todo" }
            val cal = apps.first { it.appId == "paos.calendar" }
            listOf(
                notes to listOf("notes.read", "notes.write"),
                todo to listOf("todo.read", "todo.write"),
                cal to listOf("calendar.read", "calendar.write")
            ).forEach { (d, perms) ->
                perms.forEach { p -> a.userSetLocalAppPermission(d.identity, p, true).getOrThrow() }
                a.userSetCloudEgress(d.identity.grantScopeKey, fp, CloudEgressDataScope.PRIVATE_CONTENT, true).getOrThrow()
                a.userSetCloudEgress(d.identity.grantScopeKey, fp, CloudEgressDataScope.APP_SUMMARY, true).getOrThrow()
            }
        }
    }

    @Test
    fun test1_threeAppAutonomousPlanReplanAndComposeUiBilingualScreenshots() {
        val a = app()
        assertEquals("0.4.9.2", BuildConfig.VERSION_NAME)
        assertEquals(21, BuildConfig.VERSION_CODE)

        val suffix = System.currentTimeMillis().toString().takeLast(5)
        val zone = ZoneId.systemDefault()
        val targetDate = ZonedDateTime.now(zone).plusDays(5).toLocalDate()
        val dayStart = targetDate.atStartOfDay(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val dayEnd = targetDate.plusDays(1).atStartOfDay(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val conflictStart = targetDate.atTime(10, 0).atZone(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val conflictEnd = targetDate.atTime(11, 0).atZone(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val freeStart = targetDate.atTime(11, 0).atZone(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val freeEnd = targetDate.atTime(12, 0).atZone(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

        val existingTitle = "P39_Blocker_$suffix"
        val plannedTodoTitle = "P39_Todo_$suffix"
        val plannedEventTitle = "P39_Review_$suffix"
        val summaryNoteTitle = "P39_Summary_$suffix"

        val mockServer = LoopbackMockHttpServer { req ->
            val body = req.body
            when {
                body.contains("PAOS Autonomous Planning Engine") && !body.contains("Replan trigger:") -> 200 to """
                    {"id":"p39-plan-1","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"goal\":\"创建筹备待办、安排日程并在冲突时动态调整，最后写入总结笔记\",\"successCriteria\":[\"Todo created\",\"Calendar scheduled without overlap\",\"Summary note created\"],\"steps\":[{\"stepId\":\"s1\",\"stepGoal\":\"创建筹备待办\",\"dependencies\":[],\"expectedOutcome\":\"待办创建完成\",\"suggestedTools\":[\"todo__create\"]},{\"stepId\":\"s2\",\"stepGoal\":\"安排 10:00 产品评审日程\",\"dependencies\":[\"s1\"],\"expectedOutcome\":\"日程创建完成\",\"suggestedTools\":[\"calendar__create\"]},{\"stepId\":\"s3\",\"stepGoal\":\"保存总结笔记\",\"dependencies\":[\"s2\"],\"expectedOutcome\":\"总结笔记已保存\",\"suggestedTools\":[\"notes__create\"]}]}"}}]}
                """.trimIndent()
                body.contains("PAOS Autonomous Planning Engine") && body.contains("Replan trigger:") -> 200 to """
                    {"id":"p39-plan-2","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"goal\":\"保留已创建待办，避开冲突改到 11:00 安排日程并写总结笔记\",\"successCriteria\":[\"Calendar scheduled at 11:00\",\"Summary note created\"],\"steps\":[{\"stepId\":\"s1\",\"stepGoal\":\"创建筹备待办\",\"dependencies\":[],\"expectedOutcome\":\"待办创建完成\",\"suggestedTools\":[\"todo__create\"]},{\"stepId\":\"s2-free\",\"stepGoal\":\"改到 11:00 空闲时段安排产品评审\",\"dependencies\":[\"s1\"],\"expectedOutcome\":\"11:00 日程创建完成\",\"suggestedTools\":[\"calendar__create\"]},{\"stepId\":\"s3\",\"stepGoal\":\"保存总结笔记\",\"dependencies\":[\"s2-free\"],\"expectedOutcome\":\"总结笔记已保存\",\"suggestedTools\":[\"notes__create\"]}]}"}}]}
                """.trimIndent()
                body.contains("strict goal verifier") -> 200 to """
                    {"id":"p39-ver","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"goalSatisfied\":true,\"reason\":\"三应用协同完成，且日历冲突已动态重规划至 11:00。\"}"}}]}
                """.trimIndent()
                body.contains("Execute step s1:") && !body.contains("\"role\":\"tool\"") -> 200 to """
                    {"id":"p39-s1","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c-s1-$suffix","type":"function","function":{"name":"todo__create","arguments":"{\"title\":\"$plannedTodoTitle\",\"priority\":\"high\"}"}}]}}]}
                """.trimIndent()
                body.contains("Execute step s2:") && !body.contains("\"role\":\"tool\"") -> 200 to """
                    {"id":"p39-s2","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c-s2-$suffix","type":"function","function":{"name":"calendar__create","arguments":"{\"title\":\"$plannedEventTitle\",\"startAt\":\"$conflictStart\",\"endAt\":\"$conflictEnd\",\"timeZone\":\"${zone.id}\",\"allowOverlap\":false}"}}]}}]}
                """.trimIndent()
                body.contains("Execute step s2-free:") && !body.contains("\"role\":\"tool\"") -> 200 to """
                    {"id":"p39-s2f","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c-s2f-$suffix","type":"function","function":{"name":"calendar__create","arguments":"{\"title\":\"$plannedEventTitle\",\"startAt\":\"$freeStart\",\"endAt\":\"$freeEnd\",\"timeZone\":\"${zone.id}\",\"allowOverlap\":false}"}}]}}]}
                """.trimIndent()
                body.contains("Execute step s3:") && !body.contains("\"role\":\"tool\"") -> 200 to """
                    {"id":"p39-s3","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c-s3-$suffix","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"$summaryNoteTitle\",\"content\":\"Rescheduled $plannedEventTitle to 11:00-12:00 with $plannedTodoTitle.\"}"}}]}}]}
                """.trimIndent()
                else -> 200 to """
                    {"id":"p39-done","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"已完成待办创建、冲突顺延至 11:00–12:00 及总结笔记保存（$summaryNoteTitle）。"}}]}
                """.trimIndent()
            }
        }

        try {
            val cfg = ModelProviderConfig(
                providerName = "MockPhase39",
                baseUrl = mockServer.baseUrl,
                modelId = "mock-p39-auto",
                allowInsecureHttpForTests = true,
                streamingEnabled = false
            )
            a.modelConfigStore.saveConfig(cfg, "sk-p39-e2e-secret-$suffix").getOrThrow()
            val fp = cfg.computeFingerprint()
            grantTriAppPermissionsAndEgress(fp)

            // Seed blocking Calendar event at 10:00–11:00 via real Binder IPC
            runBlocking {
                val seed = a.gateway.callTool(
                    "paos.calendar",
                    "calendar.create",
                    buildJsonObject {
                        put("title", existingTitle)
                        put("startAt", conflictStart)
                        put("endAt", conflictEnd)
                        put("timeZone", zone.id)
                        put("allowOverlap", true)
                    },
                    idempotencyKey = "seed-p39-$suffix"
                )
                assertTrue("Seed calendar event must succeed", seed.envelope.isSuccess)
            }

            // Switch to zh-CN first to capture Chinese UI
            composeRule.runOnUiThread {
                AppLocaleManager.applyOption(AppLanguageOption.SIMPLIFIED_CHINESE)
            }
            composeRule.waitForIdle()
            a.sessionController.startNewChat()

            composeRule.onNodeWithTag("tab_chat").performClick()
            composeRule.onNodeWithTag("input_chat_message")
                .performTextInput("先创建待办，再安排 10:00 日程，如果冲突就调整到空闲时间，最后在笔记里写总结")
            composeRule.onNodeWithTag("btn_send_chat").performClick()

            // Approve 4 write requests sequentially: todo.create, calendar.create(10:00 conflict), calendar.create(11:00 free), notes.create
            repeat(4) {
                composeRule.waitUntil(15_000L) {
                    composeRule.onAllNodesWithTag("dialog_approval").fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.onNodeWithTag("btn_approve_action").performClick()
            }

            composeRule.waitUntil(15_000L) {
                a.sessionController.runStatus.value.state == RunState.COMPLETED &&
                    composeRule.onAllNodesWithTag("card_autonomous_plan").fetchSemanticsNodes().isNotEmpty() &&
                    composeRule.onAllNodesWithTag("badge_plan_verification").fetchSemanticsNodes().isNotEmpty()
            }

            composeRule.onNodeWithTag("card_autonomous_plan").assertIsDisplayed()
            composeRule.onNodeWithTag("badge_plan_replanned").assertIsDisplayed()
            composeRule.onNodeWithTag("badge_plan_verification").assertIsDisplayed()

            val lastAuto = a.sessionController.lastAutonomousResult.value
            assertNotNull("AutonomousExecutionResult must be recorded", lastAuto)
            assertEquals(GoalVerificationStatus.COMPLETED, lastAuto!!.verification.status)
            assertEquals("Exactly 1 dynamic replan must occur", 1, lastAuto.budgetUsage.replansUsed)
            assertEquals("Plan revision must be 2", 2, lastAuto.plan?.planRevision)

            // Capture zh-CN screenshot of completed + replanned + verified Plan Card
            saveScreenshot("01_plan_card_zh_cn")

            // Verify Simple Mode collapses detailed steps while keeping verification & replan badges visible!
            a.themeSettingsStore.setSimpleMode(true)
            composeRule.waitForIdle()
            assertTrue(
                "Simple Mode must collapse plan step list by default",
                composeRule.onAllNodesWithTag("list_plan_steps").fetchSemanticsNodes().isEmpty()
            )
            composeRule.onNodeWithTag("badge_plan_verification").assertIsDisplayed()
            saveScreenshot("02_plan_card_simple_mode_zh")
            a.themeSettingsStore.setSimpleMode(false)
            composeRule.waitForIdle()

            // Switch to English and capture bilingual screenshot of the exact same Plan Card!
            composeRule.runOnUiThread {
                AppLocaleManager.applyOption(AppLanguageOption.ENGLISH)
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("card_autonomous_plan").assertIsDisplayed()
            saveScreenshot("03_plan_card_en")

            // Verify REAL Notes, Todo, Calendar databases via Binder: ZERO duplicate Todo, 1 free-slot Calendar, 1 Note!
            runBlocking {
                val todos = a.gateway.callTool("paos.todo", "todo.list", buildJsonObject { put("status", "all") })
                    .envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
                assertEquals(
                    "Exactly 1 todo must exist (ZERO duplicate across replan!)",
                    1,
                    todos.count { it.jsonObject["title"]!!.jsonPrimitive.content == plannedTodoTitle }
                )

                val events = a.gateway.callTool(
                    "paos.calendar",
                    "calendar.list",
                    buildJsonObject { put("rangeStart", dayStart); put("rangeEnd", dayEnd) }
                ).envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
                val matchingEvents = events.filter { it.jsonObject["title"]!!.jsonPrimitive.content == plannedEventTitle }
                assertEquals("Exactly 1 non-overlapping calendar event must exist", 1, matchingEvents.size)
                assertEquals(freeStart, matchingEvents.first().jsonObject["startAt"]!!.jsonPrimitive.content)
                assertEquals(freeEnd, matchingEvents.first().jsonObject["endAt"]!!.jsonPrimitive.content)

                val notes = a.gateway.callTool("paos.notes", "notes.list", buildJsonObject {})
                    .envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
                assertEquals(
                    "Exactly 1 summary note must exist",
                    1,
                    notes.count { it.jsonObject["title"]!!.jsonPrimitive.content == summaryNoteTitle }
                )
            }
            Log.i("PAOS_PHASE39_E2E", "test1 PASSED: 3-app plan + Calendar conflict replan + 0 duplicates + zh/en/SimpleMode UI verified")
        } finally {
            composeRule.runOnUiThread {
                AppLocaleManager.applyOption(AppLanguageOption.FOLLOW_SYSTEM)
            }
            mockServer.close()
        }
    }

    @Test
    fun test2_encryptedCheckpointPersistenceMigrationAndSafeRecovery() {
        val a = app()
        val suffix = System.currentTimeMillis().toString().takeLast(5)
        val secretGoalMarker = "P39_SECRET_CHECKPOINT_GOAL_$suffix"
        val resumedNoteTitle = "P39_ResumedNote_$suffix"

        // 1. Verify Room v3 -> v4 Migration preserves existing data and creates autonomous_task_checkpoints
        val migDbName = "p39_mig_verify_$suffix.db"
        a.deleteDatabase(migDbName)
        try {
            val helper = FrameworkSQLiteOpenHelperFactory().create(
                SupportSQLiteOpenHelper.Configuration.builder(a)
                    .name(migDbName)
                    .callback(object : SupportSQLiteOpenHelper.Callback(3) {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            db.execSQL("CREATE TABLE conversations (conversationId TEXT NOT NULL PRIMARY KEY, encryptedTitle TEXT NOT NULL, createdAtEpochMs INTEGER NOT NULL, updatedAtEpochMs INTEGER NOT NULL, providerFingerprint TEXT)")
                            db.execSQL("CREATE INDEX index_conversations_updatedAtEpochMs ON conversations(updatedAtEpochMs)")
                            db.execSQL("CREATE TABLE chat_messages (messageId TEXT NOT NULL PRIMARY KEY, conversationId TEXT NOT NULL, role TEXT NOT NULL, encryptedContent TEXT NOT NULL, createdAtEpochMs INTEGER NOT NULL, messageStatus TEXT NOT NULL, hasUncertainWrite INTEGER NOT NULL, noticeCode TEXT, providerFingerprint TEXT, egressGrantKeysCsv TEXT NOT NULL DEFAULT '', usedOneTimeEgress INTEGER NOT NULL DEFAULT 0, provenanceVersion INTEGER NOT NULL DEFAULT 1, redactedByRevocation INTEGER NOT NULL DEFAULT 0, memoryProvenanceCsv TEXT NOT NULL DEFAULT '', FOREIGN KEY(conversationId) REFERENCES conversations(conversationId) ON DELETE CASCADE)")
                            db.execSQL("CREATE INDEX index_chat_messages_conversationId_createdAtEpochMs ON chat_messages(conversationId, createdAtEpochMs)")
                            db.execSQL("CREATE TABLE tool_execution_summaries (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, conversationId TEXT NOT NULL, messageId TEXT NOT NULL, runId TEXT NOT NULL, toolCallId TEXT NOT NULL, appId TEXT NOT NULL, appName TEXT NOT NULL, toolName TEXT NOT NULL, sideEffect TEXT NOT NULL, status TEXT NOT NULL, durationMs INTEGER NOT NULL, outcomeUncertain INTEGER NOT NULL, cloudEgressBlocked INTEGER NOT NULL, deviceName TEXT NOT NULL, createdAtEpochMs INTEGER NOT NULL, FOREIGN KEY(conversationId) REFERENCES conversations(conversationId) ON DELETE CASCADE)")
                            db.execSQL("CREATE INDEX index_tool_execution_summaries_conversationId ON tool_execution_summaries(conversationId)")
                            db.execSQL("CREATE INDEX index_tool_execution_summaries_messageId ON tool_execution_summaries(messageId)")
                            db.execSQL("CREATE TABLE deleted_conversations (conversationId TEXT NOT NULL PRIMARY KEY, deletedAtEpochMs INTEGER NOT NULL)")
                            db.execSQL("INSERT INTO conversations VALUES ('conv-v3', 'enc-title', 1000, 1000, 'fp-v3')")
                        }
                        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                    })
                    .build()
            )
            helper.writableDatabase.close()

            val migratedDb = Room.databaseBuilder(a, SessionDatabase::class.java, migDbName)
                .addMigrations(
                    SessionDatabase.MIGRATION_1_2,
                    SessionDatabase.MIGRATION_2_3,
                    SessionDatabase.MIGRATION_3_4,
                    SessionDatabase.MIGRATION_4_5
                )
                .build()
            val migratedRepo = SessionRepository(migratedDb, AndroidKeystoreChatCipher())
            try {
                runBlocking {
                    assertNotNull("Existing v3 conversation must survive v3->v4 migration", migratedDb.sessionDao().getConversation("conv-v3"))
                    val cp = AutonomousTaskCheckpoint(
                        taskId = "cp-enc-$suffix",
                        conversationId = "conv-v3",
                        logicalRunId = "auto-enc-$suffix",
                        userGoal = secretGoalMarker,
                        path = TaskExecutionPath.SLOW,
                        plan = TaskPlan(
                            planId = "plan-enc-$suffix",
                            goal = secretGoalMarker,
                            steps = listOf(PlanStep("s1", "Step 1", status = PlanStepStatus.PENDING))
                        ),
                        status = GoalVerificationStatus.INTERRUPTED,
                        budgetUsage = BudgetUsageSnapshot(20, 1, 30, 0, 50, 0, 3, 100L, 300_000L),
                        providerFingerprint = "fp-v3",
                        checkpointSchemaVersion = AutonomousTaskCheckpoint.CURRENT_SCHEMA_VERSION
                    )
                    assertTrue(migratedRepo.saveAutonomousCheckpoint(cp, egressGrantKeys = setOf("scope|fp-v3|private_content")))
                    val loaded = migratedRepo.loadLatestResumableCheckpoint()
                    assertNotNull(loaded)
                    assertEquals(secretGoalMarker, loaded!!.userGoal)

                    // Verify raw SQLite database file contains ZERO plaintext goal marker!
                    migratedDb.close()
                    val dbBytes = a.getDatabasePath(migDbName).readText(Charsets.ISO_8859_1)
                    assertFalse("Checkpoint payload MUST be encrypted at rest in SQLite!", dbBytes.contains(secretGoalMarker))
                }
            } finally {
                runCatching { migratedDb.close() }
            }
        } finally {
            a.deleteDatabase(migDbName)
        }

        // 2. Verify live UI RecoverableCheckpointCard + explicit Resume skips completed step 1 & executes ONLY pending step 2!
        val mockServer = LoopbackMockHttpServer { req ->
            val body = req.body
            when {
                body.contains("strict goal verifier") -> 200 to """
                    {"id":"p39-res-ver","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"goalSatisfied\":true,\"reason\":\"Resumed step verified cleanly\"}"}}]}
                """.trimIndent()
                body.contains("Execute step s2") && !body.contains("\"role\":\"tool\"") -> 200 to """
                    {"id":"p39-res-s2","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c-res-$suffix","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"$resumedNoteTitle\",\"content\":\"Created on safe resume\"}"}}]}}]}
                """.trimIndent()
                else -> 200 to """
                    {"id":"p39-res-done","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Safe checkpoint resume completed: $resumedNoteTitle"}}]}
                """.trimIndent()
            }
        }

        try {
            val cfg = ModelProviderConfig(
                providerName = "MockResumeP39",
                baseUrl = mockServer.baseUrl,
                modelId = "mock-p39-resume",
                allowInsecureHttpForTests = true,
                streamingEnabled = false
            )
            a.modelConfigStore.saveConfig(cfg, "sk-p39-resume-e2e-$suffix").getOrThrow()
            val fp = cfg.computeFingerprint()
            grantTriAppPermissionsAndEgress(fp)

            val apps = runBlocking { a.gateway.rescanApps() }
            val todo = apps.first { it.appId == "paos.todo" }
            val todoTrustRef = runBlocking {
                a.secureToolExecutor.listAuthorizedTools().first { it.trustRef.appId == "paos.todo" }.trustRef
            }
            val todoGen = runBlocking {
                a.secureToolExecutor.queryAppInstanceGeneration(todoTrustRef)
            }

            val interruptedCp = AutonomousTaskCheckpoint(
                taskId = "cp-live-$suffix",
                conversationId = "conv-live-$suffix",
                logicalRunId = "auto-interrupted-$suffix",
                userGoal = "先创建待办再保存恢复笔记",
                path = TaskExecutionPath.SLOW,
                plan = TaskPlan(
                    planId = "plan-live-$suffix",
                    planRevision = 1,
                    goal = "先创建待办再保存恢复笔记",
                    steps = listOf(
                        PlanStep(
                            stepId = "s1",
                            stepGoal = "已完成：创建待办",
                            status = PlanStepStatus.COMPLETED,
                            summary = "Already committed before interruption",
                            suggestedTools = listOf("todo__create"),
                            evidenceRefs = listOf(
                                TaskEvidenceRef(
                                    stepId = "s1",
                                    toolCallId = "orig-s1",
                                    appId = "paos.todo",
                                    appName = "PAOS Todo",
                                    aapToolName = "todo.create",
                                    sideEffect = SideEffect.WRITE,
                                    status = "SUCCESS",
                                    idempotencyKey = "idem-s1-$suffix",
                                    writeCommitted = true,
                                    appInstanceGeneration = todoGen,
                                    targetGrantScopeKey = todo.identity.grantScopeKey
                                )
                            )
                        ),
                        PlanStep(
                            stepId = "s2",
                            stepGoal = "待恢复：保存恢复笔记",
                            dependencies = listOf("s1"),
                            status = PlanStepStatus.PENDING,
                            suggestedTools = listOf("notes__create")
                        )
                    )
                ),
                status = GoalVerificationStatus.INTERRUPTED,
                evidenceRefs = listOf(
                    TaskEvidenceRef(
                        stepId = "s1",
                        toolCallId = "orig-s1",
                        appId = "paos.todo",
                        appName = "PAOS Todo",
                        aapToolName = "todo.create",
                        sideEffect = SideEffect.WRITE,
                        status = "SUCCESS",
                        idempotencyKey = "idem-s1-$suffix",
                        writeCommitted = true,
                        appInstanceGeneration = todoGen,
                        targetGrantScopeKey = todo.identity.grantScopeKey
                    )
                ),
                observedAppInstanceGenerations = if (todoGen != null) mapOf(todo.identity.grantScopeKey to todoGen) else emptyMap(),
                budgetUsage = BudgetUsageSnapshot(20, 2, 30, 1, 50, 0, 3, 200L, 300_000L),
                providerFingerprint = fp,
                checkpointSchemaVersion = AutonomousTaskCheckpoint.CURRENT_SCHEMA_VERSION
            )

            runBlocking {
                a.sessionRepository.saveAutonomousCheckpoint(interruptedCp)
            }
            a.sessionController.startNewChat()
            a.sessionController.refreshRecoverableCheckpoint()

            composeRule.waitUntil(5_000L) {
                composeRule.onAllNodesWithTag("card_recoverable_checkpoint").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("card_recoverable_checkpoint").assertIsDisplayed()
            saveScreenshot("04_recoverable_checkpoint_card")

            // Explicitly click Resume Task -> must request approval for step s2 (notes.create) and NEVER re-run todo.create!
            composeRule.onNodeWithTag("btn_resume_checkpoint").performClick()

            composeRule.waitUntil(15_000L) {
                composeRule.onAllNodesWithTag("dialog_approval").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_approve_action").performClick()

            composeRule.waitUntil(15_000L) {
                a.sessionController.runStatus.value.state == RunState.COMPLETED &&
                    a.sessionController.lastAutonomousResult.value?.taskId == interruptedCp.taskId
            }

            val resumed = a.sessionController.lastAutonomousResult.value!!
            assertEquals(GoalVerificationStatus.COMPLETED, resumed.verification.status)
            assertEquals("Only pending step s2 (notes.create) must have executed on resume", listOf("notes.create"), resumed.toolRecords.map { it.aapToolName })
            assertNull("Completed checkpoint should no longer appear as resumable", a.sessionController.recoverableCheckpoint.value)
            Log.i("PAOS_PHASE39_E2E", "test2 PASSED: v3->v4 migration + AES-GCM encryption + explicit safe checkpoint recovery verified")
        } finally {
            mockServer.close()
        }
    }
}
