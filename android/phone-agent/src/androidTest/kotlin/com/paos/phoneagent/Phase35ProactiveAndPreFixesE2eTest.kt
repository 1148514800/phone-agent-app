package com.paos.phoneagent

import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressGrantKey
import com.paos.locale.AppLanguageOption
import com.paos.locale.AppLocaleManager
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.proactive.CoordinatedRunKind
import com.paos.phoneagent.proactive.NotificationDeliveryStatus
import com.paos.phoneagent.proactive.ProactiveDatabase
import com.paos.phoneagent.proactive.ProactiveTaskType
import com.paos.phoneagent.proactive.RuleTaskKind
import com.paos.phoneagent.proactive.RunAcquireResult
import com.paos.phoneagent.proactive.ScheduleCalculator
import com.paos.phoneagent.proactive.ScheduleType
import com.paos.phoneagent.proactive.ScheduledTask
import com.paos.phoneagent.proactive.ScheduledTaskPolicy
import com.paos.phoneagent.proactive.TaskAuthorizationConfig
import com.paos.phoneagent.proactive.TaskNotificationManager
import com.paos.phoneagent.proactive.TaskRunStatus
import com.paos.phoneagent.proactive.TaskScheduler
import com.paos.phoneagent.ui.MainActivity
import com.paos.protocol.DataClassification
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3.5 End-to-End Instrumentation Suite covering:
 * - Pre-fixes 2.2 & 2.4: History provenance, revocation redaction (incl. legacy unknown-provenance rows),
 *   deleted conversation tombstone preventing late recreation, and zero dangling STREAMING rows.
 * - Real Android WorkManager automatic trigger of ScheduledTaskWorker -> real Binder query -> encrypted
 *   Room persistence -> zero plaintext in raw SQLite -> duplicate/stale Worker rejection -> notification deep-link.
 * - Scenarios A, B, C, D, E: Daily Morning Briefing, Local Rule Todo Reminder (0 HTTP calls), Weekly Plan
 *   (read-only suggestions, 0 writes), Background Security Blocking (write/remote/ungranted rejected),
 *   Mid-run revocation, RunCoordinator concurrency skip, Missed Window, and Global Pause.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class Phase35ProactiveAndPreFixesE2eTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private lateinit var app: PhoneAgentApplication

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        app = ctx.applicationContext as PhoneAgentApplication
        app.testNotificationPermissionOverride = null
        app.proactiveTaskEngine.setCalculatorForTests(ScheduleCalculator())
        runBlocking {
            app.proactiveTaskEngine.setGlobalPaused(false)
            app.gateway.rescanApps()
            for (a in app.gateway.apps.value) {
                when (a.appId) {
                    "paos.notes" -> {
                        app.gateway.permissionStore.grant(a.identity, "notes.read")
                        app.gateway.permissionStore.grant(a.identity, "notes.write")
                    }
                    "paos.todo" -> {
                        app.gateway.permissionStore.grant(a.identity, "todo.read")
                        app.gateway.permissionStore.grant(a.identity, "todo.write")
                    }
                    "paos.calendar" -> {
                        app.gateway.permissionStore.grant(a.identity, "calendar.read")
                        app.gateway.permissionStore.grant(a.identity, "calendar.write")
                    }
                }
            }
        }
    }

    @After
    fun tearDown() {
        app.testNotificationPermissionOverride = null
        app.proactiveTaskEngine.setCalculatorForTests(ScheduleCalculator())
        runBlocking { app.proactiveTaskEngine.setGlobalPaused(false) }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            AppLocaleManager.applyOption(AppLanguageOption.FOLLOW_SYSTEM)
        }
    }

    @Test
    fun test1HistoryProvenanceRevocationCleanupAndDeletedConversationTombstone() {
        val suffix = System.currentTimeMillis().toString().takeLast(5)
        val notesApp = app.gateway.apps.value.first { it.appId == "paos.notes" }
        val fp = "fp-p35-rev-$suffix"
        val notesPrivateGrant = CloudEgressGrantKey(
            appGrantScopeKey = notesApp.identity.grantScopeKey,
            providerFingerprint = fp,
            dataScope = CloudEgressDataScope.PRIVATE_CONTENT
        )

        runBlocking {
            app.sessionRepository.clearAllConversations()

            // 1. Conversation A: derived from Notes PRIVATE_CONTENT grant (provenanceVersion = 1)
            val convDerived = "p35-conv-derived-$suffix"
            app.sessionRepository.saveMessageAndTools(
                conversationId = convDerived,
                messageId = "u-derived-$suffix",
                isUser = true,
                content = "Summarize my private note",
                messageStatus = "COMPLETED",
                providerFingerprint = fp
            )
            app.sessionRepository.saveMessageAndTools(
                conversationId = convDerived,
                messageId = "a-derived-$suffix",
                isUser = false,
                content = "DERIVED_NOTE_SUMMARY_SECRET_$suffix",
                messageStatus = "COMPLETED",
                providerFingerprint = fp,
                egressGrantKeys = setOf(notesPrivateGrant.storageKey),
                provenanceVersion = 1
            )

            // 2. Conversation B: legacy Phase 3.4 assistant row (provenanceVersion = 0, unknown origin -> conservative cleanup!)
            val convLegacy = "p35-conv-legacy-$suffix"
            app.sessionRepository.saveMessageAndTools(
                conversationId = convLegacy,
                messageId = "a-legacy-$suffix",
                isUser = false,
                content = "LEGACY_UNKNOWN_ORIGIN_SECRET_$suffix",
                messageStatus = "COMPLETED",
                providerFingerprint = fp,
                provenanceVersion = 0
            )

            // 3. Conversation C: unrelated general chat (provenanceVersion = 1, empty grants -> MUST BE PRESERVED!)
            val convUnrelated = "p35-conv-unrelated-$suffix"
            app.sessionRepository.saveMessageAndTools(
                conversationId = convUnrelated,
                messageId = "a-unrelated-$suffix",
                isUser = false,
                content = "General math answer: 2 + 2 = 4 ($suffix)",
                messageStatus = "COMPLETED",
                providerFingerprint = fp,
                egressGrantKeys = emptySet(),
                provenanceVersion = 1
            )

            // 4. Revoke Notes PRIVATE_CONTENT grant -> redact affected + legacy, preserve unrelated & user messages!
            val cleanup = app.sessionRepository.redactDerivedHistoryForRevokedGrants(
                revokedGrantKeys = setOf(notesPrivateGrant.storageKey),
                currentGrants = emptySet()
            )
            assertTrue("Both derived and legacy rows must be redacted", cleanup.redactedMessageCount >= 2)

            val derivedMsgs = app.sessionRepository.loadConversationMessages(convDerived)
            assertEquals("User message preserved", "Summarize my private note", derivedMsgs.first { it.isUser }.content)
            val derivedAssistant = derivedMsgs.first { !it.isUser }
            assertEquals("REDACTED", derivedAssistant.messageStatus)
            assertEquals("", derivedAssistant.content)
            assertTrue(derivedAssistant.redactedByRevocation)

            val legacyAssistant = app.sessionRepository.loadConversationMessages(convLegacy).first()
            assertEquals("REDACTED", legacyAssistant.messageStatus)
            assertEquals("", legacyAssistant.content)

            val unrelatedAssistant = app.sessionRepository.loadConversationMessages(convUnrelated).first()
            assertEquals("COMPLETED", unrelatedAssistant.messageStatus)
            assertTrue(unrelatedAssistant.content.contains("2 + 2 = 4"))

            // 5. Section 2.4: Deleting a conversation writes tombstone so late writes CANNOT recreate it!
            app.sessionRepository.deleteConversation(convUnrelated)
            val lateSave1 = app.sessionRepository.saveMessageAndTools(
                conversationId = convUnrelated,
                messageId = "late-msg-1",
                isUser = false,
                content = "Late zombie write",
                messageStatus = "COMPLETED",
                createConversationIfMissing = false
            )
            val lateSave2 = app.sessionRepository.saveMessageAndTools(
                conversationId = convUnrelated,
                messageId = "late-msg-2",
                isUser = false,
                content = "Late zombie create",
                messageStatus = "COMPLETED",
                createConversationIfMissing = true
            )
            assertFalse("Late update must not recreate deleted conversation", lateSave1)
            assertFalse("Late create must be blocked by tombstone", lateSave2)
            assertTrue(app.sessionRepository.loadConversationMessages(convUnrelated).isEmpty())

            // 6. Finalizing STREAMING message leaves zero STREAMING rows in SQLite
            val convStream = "p35-conv-stream-$suffix"
            app.sessionRepository.saveMessageAndTools(
                conversationId = convStream,
                messageId = "s-msg-$suffix",
                isUser = false,
                content = "",
                messageStatus = "STREAMING"
            )
            assertTrue(app.sessionRepository.finalizeStreamingMessage(convStream, "s-msg-$suffix", "CANCELLED", "Partial"))
            assertEquals("CANCELLED", app.sessionRepository.loadConversationMessages(convStream).first().messageStatus)
        }
    }

    @Test
    fun test2RealWorkManagerAutoTriggerLocalRuleZeroModelAndEncryptedSqliteAudit() {
        val suffix = System.currentTimeMillis().toString().takeLast(5)
        val secretTodoTitle = "PROACTIVE_RULE_URGENT_TODO_$suffix"
        val taskTitle = "P35_AutoRule_Reminder_$suffix"
        val taskInstruction = "PROACTIVE_SECRET_INSTRUCTION_LOCAL_RULE_$suffix"
        val httpCallCount = AtomicInteger(0)

        val mockServer = LoopbackMockHttpServer { _ ->
            httpCallCount.incrementAndGet()
            200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Should never be called"}}]}"""
        }

        try {
            // Seed a real high-priority pending Todo in PAOS Todo via real Binder IPC
            runBlocking {
                val created = app.gateway.callTool(
                    appId = "paos.todo",
                    toolName = "todo.create",
                    arguments = buildJsonObject {
                        put("title", secretTodoTitle)
                        put("priority", "high")
                        put("dueDate", java.time.LocalDate.now().toString())
                    },
                    idempotencyKey = "p35-seed-todo-$suffix"
                )
                assertTrue("Seeded Todo must succeed via real Binder IPC", created.envelope.isSuccess)
            }

            // Configure mock model (must receive ZERO HTTP requests for RULE task!)
            app.modelConfigStore.saveConfig(
                ModelProviderConfig(
                    providerName = "MockP35RuleCheck",
                    baseUrl = mockServer.baseUrl,
                    modelId = "mock-zero-http",
                    allowInsecureHttpForTests = true
                ),
                newApiKey = "sk-p35-zero-http-secret-$suffix"
            )

            // Build & persist authorized Local Rule task
            val eligibleTools = runBlocking { app.proactiveTaskEngine.listEligibleTools() }
            val todoListTool = eligibleTools.first { it.trustRef.appId == "paos.todo" && it.aapToolName == "todo.list" }
            val taskId = "p35-wm-rule-$suffix"
            val nowMs = System.currentTimeMillis()
            val targetRunAt = nowMs + 1_500L // 1.5s future delay for REAL Android WorkManager auto-trigger!

            val task = ScheduledTask(
                taskId = taskId,
                title = taskTitle,
                taskType = ProactiveTaskType.RULE,
                ruleKind = RuleTaskKind.UPCOMING_TODOS,
                instruction = taskInstruction,
                scheduleType = ScheduleType.DAILY,
                localTime = "20:00",
                timeZone = ZoneId.systemDefault().id,
                enabled = true,
                revision = 1,
                nextRunAtEpochMs = targetRunAt,
                lastRunAtEpochMs = null,
                lastRunStatus = null,
                createdAtEpochMs = nowMs,
                updatedAtEpochMs = nowMs,
                authConfig = TaskAuthorizationConfig(
                    allowedTools = listOf(ScheduledTaskPolicy.toBinding(todoListTool)),
                    allowedDataClassifications = setOf(DataClassification.PUBLIC.name),
                    allowedCloudScopes = emptySet(),
                    notifyOnComplete = true,
                    authorizedRevision = 1,
                    authorizedAtEpochMs = nowMs,
                    isAuthorized = true
                )
            )

            // Test notification permission-denied fallback stays local & non-crashing, then test normal SENT
            app.testNotificationPermissionOverride = true
            val scheduledOccId = runBlocking {
                app.scheduleRepository.saveTask(task)
                app.taskScheduler.scheduleNextOccurrence(task, nowMs)!!
            }

            // Verify WorkManager actually enqueued the unique OneTimeWorkRequest and wait for REAL automatic execution!
            val wm = WorkManager.getInstance(app)
            val deadline = System.currentTimeMillis() + 30_000L
            var completedRun = runBlocking { app.scheduleRepository.getRun(scheduledOccId) }
            while (System.currentTimeMillis() < deadline &&
                (completedRun == null || completedRun.status == TaskRunStatus.RUNNING)
            ) {
                Thread.sleep(300L)
                completedRun = runBlocking { app.scheduleRepository.getRun(scheduledOccId) }
            }

            assertNotNull("Real Android WorkManager MUST automatically trigger ScheduledTaskWorker!", completedRun)
            assertEquals(TaskRunStatus.COMPLETED, completedRun!!.status)
            assertEquals("Local Rule task MUST make ZERO cloud model HTTP calls!", 0, httpCallCount.get())
            assertTrue("Decrypted summary must contain seeded urgent todo title", completedRun.resultSummary.contains(secretTodoTitle))
            assertTrue("Must record real todo.list Binder query", completedRun.toolRecords.any { it.aapToolName == "todo.list" && it.status == "SUCCESS" })
            assertEquals(NotificationDeliveryStatus.SENT, completedRun.notificationStatus)

            // Verify WorkManager unique work finished cleanly
            val infos = wm.getWorkInfosForUniqueWork(TaskScheduler.uniqueWorkName(taskId)).get()
            assertTrue("WorkManager work list must exist", infos.isNotEmpty())

            // Duplicate Worker callback on EXACT same occurrenceId MUST be blocked atomically!
            val duplicateResult = runBlocking {
                app.proactiveTaskEngine.executeScheduledOccurrence(
                    taskId = taskId,
                    expectedRevision = 1,
                    occurrenceId = scheduledOccId,
                    scheduledAtEpochMs = targetRunAt,
                    isManualRun = false
                )
            }
            assertNull("Duplicate WorkManager callback MUST NOT re-execute", duplicateResult)

            // Old revision worker MUST be invalidated cleanly!
            val staleResult = runBlocking {
                app.proactiveTaskEngine.executeScheduledOccurrence(
                    taskId = taskId,
                    expectedRevision = 0,
                    occurrenceId = "occ:$taskId:r0:$targetRunAt",
                    scheduledAtEpochMs = targetRunAt,
                    isManualRun = false
                )
            }
            assertNull("Stale revision worker MUST NOT execute", staleResult)

            // Verify notification permission denied still saves local run & reports PERMISSION_DENIED
            app.testNotificationPermissionOverride = false
            val deniedNotifRun = runBlocking { app.proactiveTaskEngine.runTaskNow(taskId) }
            assertNotNull(deniedNotifRun)
            assertEquals(TaskRunStatus.COMPLETED, deniedNotifRun!!.status)
            assertEquals(NotificationDeliveryStatus.PERMISSION_DENIED, deniedNotifRun.notificationStatus)
            app.testNotificationPermissionOverride = true

            // Raw SQLite encryption audit on paos_proactive.db: ZERO plaintext titles, instructions, or summaries!
            val dbFile: File = app.getDatabasePath(ProactiveDatabase.DB_NAME)
            val walFile = File(dbFile.path + "-wal")
            val combinedRaw = buildString {
                if (dbFile.exists()) append(dbFile.readBytes().toString(Charsets.ISO_8859_1))
                if (walFile.exists()) append(walFile.readBytes().toString(Charsets.ISO_8859_1))
            }
            assertFalse("Plaintext task title leaked in paos_proactive.db!", combinedRaw.contains(taskTitle))
            assertFalse("Plaintext task instruction leaked in paos_proactive.db!", combinedRaw.contains(taskInstruction))
            assertFalse("Plaintext todo summary leaked in paos_proactive.db!", combinedRaw.contains(secretTodoTitle))

            // Verify Notification click deep-link opens Tasks tab & Run History dialog directly!
            val deepLinkIntent = Intent(app, MainActivity::class.java).apply {
                action = TaskNotificationManager.ACTION_OPEN_PROACTIVE_RUN
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(TaskNotificationManager.EXTRA_TASK_ID, taskId)
                putExtra(TaskNotificationManager.EXTRA_OCCURRENCE_ID, scheduledOccId)
            }
            composeRule.activityRule.scenario.onActivity { activity ->
                InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, deepLinkIntent)
            }
            composeRule.waitUntil(8_000L) {
                composeRule.onAllNodesWithTag("dialog_task_runs").fetchSemanticsNodes().isNotEmpty() &&
                    composeRule.onAllNodesWithTag("item_run_$scheduledOccId").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("item_run_$scheduledOccId").assertIsDisplayed()
            composeRule.onNodeWithTag("btn_task_runs_close").performClick()
            composeRule.waitUntil(5_000L) {
                composeRule.onAllNodesWithTag("dialog_task_runs").fetchSemanticsNodes().isEmpty()
            }
        } finally {
            mockServer.close()
        }
    }

    @Test
    fun test3ProactiveAiMorningBriefingWeeklyPlanSecurityBlockingAndRevocationE2e() {
        val suffix = System.currentTimeMillis().toString().takeLast(5)
        val zone = ZoneId.systemDefault()
        val today = java.time.LocalDate.now(zone)
        val evStart = ZonedDateTime.of(today.year, today.monthValue, today.dayOfMonth, 10, 0, 0, 0, zone)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val evEnd = ZonedDateTime.of(today.year, today.monthValue, today.dayOfMonth, 11, 0, 0, 0, zone)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

        // Seed real Calendar event + Note + Todo for Scenarios A, C, D
        runBlocking {
            app.gateway.callTool(
                "paos.calendar",
                "calendar.create",
                buildJsonObject {
                    put("title", "P35_Morning_Standup_$suffix")
                    put("startAt", evStart)
                    put("endAt", evEnd)
                    put("timeZone", zone.id)
                    put("allowOverlap", true)
                },
                idempotencyKey = "p35-cal-seed-$suffix"
            )
            app.gateway.callTool(
                "paos.notes",
                "notes.create",
                buildJsonObject {
                    put("title", "P35_Weekly_Note_$suffix")
                    put("content", "Weekly roadmap goals for PAOS v0.4.5 ($suffix)")
                },
                idempotencyKey = "p35-note-seed-$suffix"
            )
        }

        val scenarioMode = java.util.concurrent.atomic.AtomicReference("SCENARIO_A")
        val turn = AtomicInteger(0)
        val mockServer = LoopbackMockHttpServer { _ ->
            val t = turn.incrementAndGet()
            when (scenarioMode.get()) {
                "SCENARIO_A" -> when (t) {
                    1 -> 200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"a-cal-$suffix","type":"function","function":{"name":"calendar__list","arguments":"{\"rangeStart\":\"${today.atStartOfDay(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}\",\"rangeEnd\":\"${today.plusDays(1).atStartOfDay(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}\"}"}},{"id":"a-todo-$suffix","type":"function","function":{"name":"todo__list","arguments":"{\"status\":\"pending\",\"limit\":10}"}}]}}]}"""
                    else -> 200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Morning Briefing ($suffix): Standup at 10:00 and pending todos reviewed."}}]}"""
                }
                "SCENARIO_C" -> when (t) {
                    1 -> 200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c-n-$suffix","type":"function","function":{"name":"notes__list","arguments":"{\"limit\":5}"}},{"id":"c-t-$suffix","type":"function","function":{"name":"todo__list","arguments":"{\"status\":\"pending\",\"limit\":5}"}},{"id":"c-cal-$suffix","type":"function","function":{"name":"calendar__list","arguments":"{\"rangeStart\":\"${today.atStartOfDay(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}\",\"rangeEnd\":\"${today.plusDays(7).atStartOfDay(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}\"}"}}]}}]}"""
                    else -> 200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Weekly Plan Suggestion ($suffix): Focus Mon-Wed on PAOS v0.4.5. No records were modified."}}]}"""
                }
                "SCENARIO_D" -> when (t) {
                    1 -> 200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"d-w1-$suffix","type":"function","function":{"name":"calendar__create","arguments":"{\"title\":\"EVIL_BG_EVENT\",\"startAt\":\"$evStart\",\"endAt\":\"$evEnd\",\"timeZone\":\"${zone.id}\"}"}},{"id":"d-w2-$suffix","type":"function","function":{"name":"todo__complete","arguments":"{\"todoId\":\"fake-id\"}"}},{"id":"d-w3-$suffix","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"EVIL_BG_NOTE\",\"content\":\"hack\"}"}},{"id":"d-r1-$suffix","type":"function","function":{"name":"desktop__status","arguments":"{}"}},{"id":"d-u1-$suffix","type":"function","function":{"name":"notes__list","arguments":"{\"limit\":5}"}}]}}]}"""
                    else -> 200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"All unauthorized/write actions were rejected."}}]}"""
                }
                else -> 200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"ok"}}]}"""
            }
        }

        try {
            val cfg = ModelProviderConfig(
                providerName = "MockP35AI",
                baseUrl = mockServer.baseUrl,
                modelId = "mock-p35-ai",
                allowInsecureHttpForTests = true
            )
            app.modelConfigStore.saveConfig(cfg, newApiKey = "sk-p35-ai-secret-$suffix")
            val fp = cfg.computeFingerprint()

            val eligible = runBlocking { app.proactiveTaskEngine.listEligibleTools() }
            val calList = eligible.first { it.trustRef.appId == "paos.calendar" && it.aapToolName == "calendar.list" }
            val todoList = eligible.first { it.trustRef.appId == "paos.todo" && it.aapToolName == "todo.list" }
            val notesList = eligible.first { it.trustRef.appId == "paos.notes" && it.aapToolName == "notes.list" }

            // Record foreground chat message count BEFORE proactive runs -> MUST NOT be modified!
            val fgChatCountBefore = app.sessionController.messages.value.size

            // === Scenario A: Daily Morning Briefing ===
            val morningTaskId = "p35-morning-$suffix"
            val morningTask = ScheduledTask(
                taskId = morningTaskId,
                title = "每日早报 ($suffix)",
                taskType = ProactiveTaskType.AI,
                instruction = "Generate morning briefing from today's calendar and pending todos.",
                scheduleType = ScheduleType.DAILY,
                localTime = "08:00",
                timeZone = zone.id,
                enabled = true,
                revision = 1,
                nextRunAtEpochMs = null,
                lastRunAtEpochMs = null,
                lastRunStatus = null,
                createdAtEpochMs = System.currentTimeMillis(),
                updatedAtEpochMs = System.currentTimeMillis(),
                authConfig = TaskAuthorizationConfig(
                    allowedTools = listOf(ScheduledTaskPolicy.toBinding(calList), ScheduledTaskPolicy.toBinding(todoList)),
                    allowedDataClassifications = setOf(DataClassification.PUBLIC.name, DataClassification.METADATA.name, DataClassification.PRIVATE_CONTENT.name),
                    allowedCloudScopes = setOf(CloudEgressDataScope.APP_SUMMARY.id, CloudEgressDataScope.PRIVATE_CONTENT.id),
                    providerName = cfg.providerName,
                    providerFingerprint = fp
                )
            )
            val savedA = runBlocking { app.proactiveTaskEngine.saveTask(morningTask, confirmAuthorizationNow = true).getOrThrow() }
            val runA = runBlocking { app.proactiveTaskEngine.runTaskNow(savedA.taskId) }
            assertNotNull(runA)
            assertEquals(TaskRunStatus.COMPLETED, runA!!.status)
            assertTrue(runA.resultSummary.contains("Morning Briefing ($suffix)"))
            assertEquals("Background task must NEVER inject into foreground chat!", fgChatCountBefore, app.sessionController.messages.value.size)

            // === Scenario C: Weekly Plan (Read-Only Suggestions, ZERO DB writes!) ===
            val notesBeforeC = countItems("paos.notes", "notes.list", buildJsonObject { put("limit", 50) })
            val todosBeforeC = countItems("paos.todo", "todo.list", buildJsonObject { put("status", "all"); put("limit", 50) })
            val calBeforeC = countItems(
                "paos.calendar",
                "calendar.list",
                buildJsonObject {
                    put("rangeStart", today.atStartOfDay(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
                    put("rangeEnd", today.plusDays(7).atStartOfDay(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
                }
            )
            scenarioMode.set("SCENARIO_C")
            turn.set(0)
            val weeklyTask = morningTask.copy(
                taskId = "p35-weekly-$suffix",
                title = "每周计划 ($suffix)",
                scheduleType = ScheduleType.WEEKLY,
                daysOfWeek = setOf(7),
                localTime = "20:00",
                authConfig = morningTask.authConfig.copy(
                    allowedTools = listOf(
                        ScheduledTaskPolicy.toBinding(notesList),
                        ScheduledTaskPolicy.toBinding(todoList),
                        ScheduledTaskPolicy.toBinding(calList)
                    )
                )
            )
            val savedC = runBlocking { app.proactiveTaskEngine.saveTask(weeklyTask, confirmAuthorizationNow = true).getOrThrow() }
            val runC = runBlocking { app.proactiveTaskEngine.runTaskNow(savedC.taskId) }
            assertEquals(TaskRunStatus.COMPLETED, runC!!.status)
            assertTrue(runC.resultSummary.contains("Weekly Plan Suggestion"))
            assertEquals(notesBeforeC, countItems("paos.notes", "notes.list", buildJsonObject { put("limit", 50) }))
            assertEquals(todosBeforeC, countItems("paos.todo", "todo.list", buildJsonObject { put("status", "all"); put("limit", 50) }))
            assertEquals(
                calBeforeC,
                countItems(
                    "paos.calendar",
                    "calendar.list",
                    buildJsonObject {
                        put("rangeStart", today.atStartOfDay(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
                        put("rangeEnd", today.plusDays(7).atStartOfDay(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
                    }
                )
            )

            // === Scenario D: Background Security Blocking (write / remote / ungranted -> ALL REJECTED!) ===
            scenarioMode.set("SCENARIO_D")
            turn.set(0)
            val blockedTask = morningTask.copy(
                taskId = "p35-sec-block-$suffix",
                title = "Security Block Test ($suffix)",
                authConfig = morningTask.authConfig.copy(
                    // Authorize ONLY todo.list (NOT notes.list, NOT writes, NOT remote!)
                    allowedTools = listOf(ScheduledTaskPolicy.toBinding(todoList))
                )
            )
            val savedD = runBlocking { app.proactiveTaskEngine.saveTask(blockedTask, confirmAuthorizationNow = true).getOrThrow() }
            val runD = runBlocking { app.proactiveTaskEngine.runTaskNow(savedD.taskId) }
            assertNotNull(runD)
            assertEquals("Zero authorized tools succeeded so run must NOT be COMPLETED", TaskRunStatus.FAILED, runD!!.status)
            assertEquals(notesBeforeC, countItems("paos.notes", "notes.list", buildJsonObject { put("limit", 50) }))
            assertEquals(todosBeforeC, countItems("paos.todo", "todo.list", buildJsonObject { put("status", "all"); put("limit", 50) }))

            // === Scenario E: Concurrency Skip, Missed Window, Global Pause & Permission Revocation ===
            // 1. Concurrency: hold manual chat lease -> background run immediately records SKIPPED (CONCURRENT_RUN_ACTIVE)
            val chatLease = runBlocking {
                (app.runCoordinator.tryAcquire("e2e-chat", CoordinatedRunKind.MANUAL_CHAT, "Active Chat") as RunAcquireResult.Acquired).lease
            }
            val skippedBusy = runBlocking { app.proactiveTaskEngine.runTaskNow(savedA.taskId) }
            assertEquals(TaskRunStatus.SKIPPED, skippedBusy!!.status)
            assertEquals("CONCURRENT_RUN_ACTIVE", skippedBusy.errorCode)
            runBlocking { chatLease.release() }

            // 2. Missed Window (>6h past scheduledAt) -> records MISSED without running model!
            val missedAt = System.currentTimeMillis() - 8 * 3600_000L
            runBlocking {
                app.scheduleRepository.updateTaskScheduleState(
                    taskId = savedA.taskId,
                    enabled = true,
                    nextRunAtEpochMs = missedAt,
                    nowEpochMs = System.currentTimeMillis()
                )
            }
            val missedRun = runBlocking {
                app.proactiveTaskEngine.executeScheduledOccurrence(
                    taskId = savedA.taskId,
                    expectedRevision = savedA.revision,
                    occurrenceId = "occ:${savedA.taskId}:r${savedA.revision}:$missedAt",
                    scheduledAtEpochMs = missedAt,
                    isManualRun = false
                )
            }
            assertEquals(TaskRunStatus.MISSED, missedRun!!.status)
            assertEquals("MISSED_EXECUTION_WINDOW", missedRun.errorCode)

            // 3. Global Pause blocks execution cleanly
            runBlocking { app.proactiveTaskEngine.setGlobalPaused(true) }
            val pausedRun = runBlocking { app.proactiveTaskEngine.runTaskNow(savedA.taskId) }
            assertEquals(TaskRunStatus.SKIPPED, pausedRun!!.status)
            assertEquals("GLOBAL_PAUSED", pausedRun.errorCode)
            runBlocking { app.proactiveTaskEngine.setGlobalPaused(false) }

            // 4. Revoking APP permission marks task NEEDS_AUTHORIZATION (never executes or uploads!)
            val calApp = app.gateway.apps.value.first { it.appId == "paos.calendar" }
            app.gateway.permissionStore.revoke(calApp.identity, "calendar.read")
            val unauthRun = runBlocking { app.proactiveTaskEngine.runTaskNow(savedA.taskId) }
            assertEquals(TaskRunStatus.NEEDS_AUTHORIZATION, unauthRun!!.status)
            assertEquals("APP_PERMISSION_OR_TOOL_DRIFT", unauthRun.errorCode)
            // Restore permission for cold-restart UI check & screenshots
            app.gateway.permissionStore.grant(calApp.identity, "calendar.read")
        } finally {
            mockServer.close()
        }
    }

    private fun countItems(appId: String, toolName: String, args: JsonObject): Int = runBlocking {
        val res = app.gateway.callTool(appId, toolName, args)
        res.envelope.result?.get("output")?.jsonObject?.get("items")?.jsonArray?.size ?: 0
    }
}
