package com.paos.phoneagent

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.autonomous.AutonomousOperationState
import com.paos.agent.core.autonomous.AutonomousTaskCheckpoint
import com.paos.agent.core.autonomous.BudgetUsageSnapshot
import com.paos.agent.core.autonomous.GoalVerificationStatus
import com.paos.agent.core.autonomous.LedgerErrorKind
import com.paos.agent.core.autonomous.LedgerReadResult
import com.paos.agent.core.autonomous.PlanStep
import com.paos.agent.core.autonomous.PlanStepStatus
import com.paos.agent.core.autonomous.TaskEvidenceRef
import com.paos.agent.core.autonomous.TaskExecutionPath
import com.paos.agent.core.autonomous.TaskPlan
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.session.storage.AndroidKeystoreChatCipher
import com.paos.phoneagent.session.storage.SessionDatabase
import com.paos.phoneagent.session.storage.SessionRepository
import com.paos.phoneagent.ui.ExecutionAuthorityLevel
import com.paos.protocol.SideEffect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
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
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3.9.1 Android Instrumentation Acceptance & Crash-Kill Recovery Suite (v0.4.9.1 / versionCode=20).
 *
 * Covers on real Android emulator with real Notes/Todo/Calendar APPs & encrypted Room SQLite:
 * 1. Real Room MIGRATION_4_5 preserving v4 data, rejecting legacy v4 checkpoint resume,
 *    AES-256-GCM encryption of BOTH checkpoints & operation ledger, and deleted-checkpoint tombstone.
 * 2. Real loopback HTTP Trap cross-provider isolation (0 HTTP hits to Provider B) & instanceGeneration drift block.
 * 3a/3b. Real two-process crash-kill recovery (`am force-stop com.paos.phoneagent` between test3a and test3b)
 *        proving ZERO duplicate writes in real PAOS Notes Room DB while resuming pending PAOS Todo write!
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class Phase391CrashRecoveryAndClosureE2eTest {

    private fun app(): PhoneAgentApplication =
        ApplicationProvider.getApplicationContext<Context>() as PhoneAgentApplication

    private class LoopbackHttpServer(
        private val responder: (Int, String) -> Pair<Int, String>
    ) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val baseUrl: String = "http://127.0.0.1:${server.localPort}/v1"
        val hits = AtomicInteger(0)
        private val running = AtomicBoolean(true)

        private val thread = Thread {
            while (running.get()) {
                val sock = try { server.accept() } catch (_: Exception) { break }
                try {
                    sock.soTimeout = 5_000
                    val inp = sock.getInputStream()
                    val headerBuf = java.io.ByteArrayOutputStream()
                    var prev3 = 0; var prev2 = 0; var prev1 = 0
                    while (true) {
                        val b = inp.read()
                        if (b == -1) break
                        headerBuf.write(b)
                        if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) break
                        prev3 = prev2; prev2 = prev1; prev1 = b
                    }
                    val headerText = headerBuf.toString(Charsets.UTF_8.name())
                    val contentLength = headerText.lines()
                        .firstOrNull { it.lowercase().startsWith("content-length:") }
                        ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                    val bodyBytes = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val r = inp.read(bodyBytes, read, contentLength - read)
                        if (r <= 0) break
                        read += r
                    }
                    val body = String(bodyBytes, 0, read, Charsets.UTF_8)
                    val n = hits.incrementAndGet()
                    val (code, resp) = responder(n, body)
                    val bytes = resp.toByteArray(Charsets.UTF_8)
                    val hdr = "HTTP/1.1 $code OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    val out = sock.getOutputStream()
                    out.write(hdr.toByteArray(Charsets.UTF_8))
                    out.write(bytes)
                    out.flush()
                } catch (_: Exception) {
                } finally {
                    runCatching { sock.close() }
                }
            }
        }.apply { isDaemon = true; start() }

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            runCatching { thread.join(500) }
        }
    }

    private fun grantNotesAndTodo(fp: String) {
        val a = app()
        val apps = runBlocking { a.gateway.rescanApps() }
        runBlocking {
            for (appId in listOf("paos.notes", "paos.todo")) {
                val reg = apps.first { it.appId == appId }
                a.userSetLocalAppPermission(reg.identity, "$appId.read".removePrefix("paos."), true).getOrThrow()
                a.userSetLocalAppPermission(reg.identity, "$appId.write".removePrefix("paos."), true).getOrThrow()
                a.userSetCloudEgress(reg.identity.grantScopeKey, fp, CloudEgressDataScope.APP_SUMMARY, true).getOrThrow()
                a.userSetCloudEgress(reg.identity.grantScopeKey, fp, CloudEgressDataScope.PRIVATE_CONTENT, true).getOrThrow()
            }
        }
    }

    @Test
    fun test1_roomMigration4To5EncryptedLedgerAndDeletedCheckpointTombstone() {
        val a = app()
        assertEquals("0.5.0", BuildConfig.VERSION_NAME)
        assertEquals(22, BuildConfig.VERSION_CODE)

        val suffix = System.currentTimeMillis().toString().takeLast(5)
        val dbName = "paos_p391_mig45_$suffix.db"
        val secretGoalMarker = "SECRET_P391_GOAL_$suffix"
        val secretOpObjId = "SECRET_OBJ_ID_$suffix"
        val cipher = AndroidKeystoreChatCipher()
        a.deleteDatabase(dbName)

        try {
            // Seed a real SQLite v4 database (matching Phase 3.9 schema exactly!)
            val rawFile = a.getDatabasePath(dbName)
            rawFile.parentFile?.mkdirs()
            val legacyCpJson = """
                {"taskId":"legacy-v4-task","conversationId":"conv-v4","logicalRunId":"auto-v4","userGoal":"Legacy v4 task","path":"SLOW","plan":{"planId":"p-v4","planRevision":1,"goal":"Legacy v4 task","steps":[{"stepId":"s1","stepGoal":"Step 1","status":"PENDING"}]},"status":"INTERRUPTED","budgetUsage":{"maxPlanSteps":20,"modelCallsUsed":1,"maxModelCalls":30,"toolCallsUsed":0,"maxToolCalls":50,"replansUsed":0,"maxReplans":3,"activeElapsedMs":100,"maxActiveDurationMs":300000},"providerFingerprint":"fp-v4","updatedAtEpochMs":1700000000000}
            """.trimIndent()
            val encLegacyCp = cipher.encrypt(legacyCpJson, "cp:legacy-v4-task")
            SQLiteDatabase.openOrCreateDatabase(rawFile, null).use { db ->
                db.execSQL("CREATE TABLE conversations (conversationId TEXT NOT NULL PRIMARY KEY, encryptedTitle TEXT NOT NULL, createdAtEpochMs INTEGER NOT NULL, updatedAtEpochMs INTEGER NOT NULL, providerFingerprint TEXT)")
                db.execSQL("CREATE INDEX index_conversations_updatedAtEpochMs ON conversations(updatedAtEpochMs)")
                db.execSQL("CREATE TABLE chat_messages (messageId TEXT NOT NULL PRIMARY KEY, conversationId TEXT NOT NULL, role TEXT NOT NULL, encryptedContent TEXT NOT NULL, createdAtEpochMs INTEGER NOT NULL, messageStatus TEXT NOT NULL, hasUncertainWrite INTEGER NOT NULL, noticeCode TEXT, providerFingerprint TEXT, egressGrantKeysCsv TEXT NOT NULL DEFAULT '', usedOneTimeEgress INTEGER NOT NULL DEFAULT 0, provenanceVersion INTEGER NOT NULL DEFAULT 1, redactedByRevocation INTEGER NOT NULL DEFAULT 0, memoryProvenanceCsv TEXT NOT NULL DEFAULT '', FOREIGN KEY(conversationId) REFERENCES conversations(conversationId) ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX index_chat_messages_conversationId_createdAtEpochMs ON chat_messages(conversationId, createdAtEpochMs)")
                db.execSQL("CREATE TABLE deleted_conversations (conversationId TEXT NOT NULL PRIMARY KEY, deletedAtEpochMs INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE tool_execution_summaries (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, conversationId TEXT NOT NULL, messageId TEXT NOT NULL, runId TEXT NOT NULL, toolCallId TEXT NOT NULL, appId TEXT NOT NULL, appName TEXT NOT NULL, toolName TEXT NOT NULL, sideEffect TEXT NOT NULL, status TEXT NOT NULL, durationMs INTEGER NOT NULL, outcomeUncertain INTEGER NOT NULL, cloudEgressBlocked INTEGER NOT NULL, deviceName TEXT NOT NULL, createdAtEpochMs INTEGER NOT NULL, FOREIGN KEY(conversationId) REFERENCES conversations(conversationId) ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX index_tool_execution_summaries_conversationId ON tool_execution_summaries(conversationId)")
                db.execSQL("CREATE INDEX index_tool_execution_summaries_messageId ON tool_execution_summaries(messageId)")
                db.execSQL("CREATE TABLE autonomous_task_checkpoints (taskId TEXT NOT NULL PRIMARY KEY, conversationId TEXT NOT NULL, status TEXT NOT NULL, planRevision INTEGER NOT NULL, hasUncertainWrite INTEGER NOT NULL, isResumable INTEGER NOT NULL, encryptedPayload TEXT NOT NULL, providerFingerprint TEXT, egressGrantKeysCsv TEXT NOT NULL DEFAULT '', usedOneTimeEgress INTEGER NOT NULL DEFAULT 0, memoryProvenanceCsv TEXT NOT NULL DEFAULT '', redactedByRevocation INTEGER NOT NULL DEFAULT 0, updatedAtEpochMs INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX index_autonomous_task_checkpoints_conversationId ON autonomous_task_checkpoints(conversationId)")
                db.execSQL("CREATE INDEX index_autonomous_task_checkpoints_updatedAtEpochMs ON autonomous_task_checkpoints(updatedAtEpochMs)")
                db.execSQL("INSERT INTO conversations VALUES ('conv-v4', '${cipher.encrypt("Legacy Chat", "conv:conv-v4:title")}', 1700000000000, 1700000000000, 'fp-v4')")
                db.execSQL("INSERT INTO autonomous_task_checkpoints VALUES ('legacy-v4-task', 'conv-v4', 'INTERRUPTED', 1, 0, 1, '$encLegacyCp', 'fp-v4', '', 0, '', 0, 1700000000000)")
                db.version = 4
            }

            // Migrate v4 -> v5 via formal MIGRATION_4_5 (NO destructive fallback!)
            val migratedDb = Room.databaseBuilder(a, SessionDatabase::class.java, dbName)
                .addMigrations(
                    SessionDatabase.MIGRATION_1_2,
                    SessionDatabase.MIGRATION_2_3,
                    SessionDatabase.MIGRATION_3_4,
                    SessionDatabase.MIGRATION_4_5
                )
                .build()
            val repo = SessionRepository(migratedDb, cipher)
            try {
                runBlocking {
                    // 1. Existing v4 conversation preserved
                    assertNotNull(migratedDb.sessionDao().getConversation("conv-v4"))

                    // 2. Legacy v4 checkpoint MUST NOT be returned as resumable!
                    assertNull("Legacy v4 checkpoint must NOT be offered by loadLatestResumableCheckpoint", repo.loadLatestResumableCheckpoint())
                    val rawLegacy = repo.loadCheckpoint("legacy-v4-task")
                    assertNotNull(rawLegacy)
                    assertEquals(1, rawLegacy!!.checkpointSchemaVersion)
                    assertFalse(rawLegacy.isResumable)

                    // 3. New v2 checkpoint + encrypted operation ledger record
                    val v2Cp = AutonomousTaskCheckpoint(
                        taskId = "v2-task-$suffix",
                        conversationId = "conv-v4",
                        logicalRunId = "auto-v2-$suffix",
                        userGoal = secretGoalMarker,
                        path = TaskExecutionPath.SLOW,
                        plan = TaskPlan("p-v2", 1, secretGoalMarker, listOf(PlanStep("s1", "Step 1", status = PlanStepStatus.PENDING))),
                        status = GoalVerificationStatus.INTERRUPTED,
                        budgetUsage = BudgetUsageSnapshot(20, 1, 30, 0, 50, 0, 3, 50L, 300_000L),
                        providerFingerprint = "fp-v5",
                        checkpointSchemaVersion = AutonomousTaskCheckpoint.CURRENT_SCHEMA_VERSION
                    )
                    assertTrue(repo.saveAutonomousCheckpoint(v2Cp))
                    assertNotNull(repo.loadLatestResumableCheckpoint())

                    val ledger = repo.createOperationLedger()
                    assertTrue(
                        ledger.recordPrepared(
                            com.paos.agent.core.autonomous.AutonomousOperationRecord(
                                taskId = "v2-task-$suffix",
                                logicalOperationId = "v2-task-$suffix#op-1",
                                stepId = "s1",
                                operationSequence = 1,
                                targetGrantScopeKey = "local-android|android-binder|cert|paos.notes",
                                targetAppId = "paos.notes",
                                targetAppName = "PAOS Notes",
                                appInstanceGeneration = "gen-1",
                                aapToolName = "notes.create",
                                sideEffect = SideEffect.WRITE,
                                canonicalArgsHash = "hash-1",
                                idempotencyKey = "pt2-testkey-$suffix",
                                state = AutonomousOperationState.PREPARED
                            )
                        )
                    )
                    assertTrue(ledger.markDispatched("v2-task-$suffix", "v2-task-$suffix#op-1"))
                    assertTrue(
                        ledger.markConfirmedSuccess(
                            taskId = "v2-task-$suffix",
                            logicalOperationId = "v2-task-$suffix#op-1",
                            businessObjectId = secretOpObjId,
                            businessRevision = 1
                        )
                    )
                    val loadedOpRes = ledger.findByLogicalOperationId("v2-task-$suffix", "v2-task-$suffix#op-1")
                    assertTrue(loadedOpRes is LedgerReadResult.Success)
                    val loadedOp = (loadedOpRes as LedgerReadResult.Success).value
                    assertNotNull(loadedOp)
                    assertEquals(AutonomousOperationState.CONFIRMED_SUCCESS, loadedOp!!.state)
                    assertEquals(secretOpObjId, loadedOp.businessObjectId)

                    // 4. Deleted checkpoint tombstone prevents late async resurrection!
                    repo.deleteCheckpoint("v2-task-$suffix")
                    assertNull(repo.loadCheckpoint("v2-task-$suffix"))
                    assertFalse("Late save MUST NOT resurrect deleted checkpoint!", repo.saveAutonomousCheckpoint(v2Cp))
                }

                // 5. Inspect raw SQLite bytes for ZERO plaintext goal or businessObjectId!
                migratedDb.close()
                val rawBytes = a.getDatabasePath(dbName).readText(Charsets.ISO_8859_1)
                assertFalse("Checkpoint goal must be encrypted at rest", rawBytes.contains(secretGoalMarker))
                assertFalse("Operation ledger payload must be encrypted at rest", rawBytes.contains(secretOpObjId))
            } finally {
                runCatching { migratedDb.close() }
            }
        } finally {
            a.deleteDatabase(dbName)
        }
    }

    @Test
    fun test2_realCrossProviderTrapAndInstanceGenerationBlockOnAndroid() {
        val a = app()
        val suffix = System.currentTimeMillis().toString().takeLast(5)
        val trapB = LoopbackHttpServer { _, _ ->
            200 to """{"id":"leak","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"SHOULD_NOT_HAPPEN"}}]}"""
        }
        trapB.use { server ->
            val cfgB = ModelProviderConfig(
                providerName = "TrapProviderB_$suffix",
                baseUrl = server.baseUrl,
                modelId = "model-b",
                allowInsecureHttpForTests = true,
                streamingEnabled = false
            )
            a.modelRoutingPolicy.update(routingMode = ModelRoutingMode.CLOUD)
            a.modelConfigStore.saveConfig(cfgB, "sk-p391-trap-b-$suffix").getOrThrow()
            val fpB = cfgB.computeFingerprint()
            grantNotesAndTodo(fpB)

            // Save a Provider A checkpoint into real Room DB and attempt resume under Provider B
            val cpA = AutonomousTaskCheckpoint(
                taskId = "cp-cross-prov-$suffix",
                conversationId = "conv-cross-$suffix",
                logicalRunId = "auto-prov-a-$suffix",
                userGoal = "Cross provider secret goal $suffix",
                path = TaskExecutionPath.SLOW,
                plan = TaskPlan(
                    "p-cross", 1, "Cross provider secret goal $suffix",
                    listOf(PlanStep("s1", "Create todo", status = PlanStepStatus.PENDING, suggestedTools = listOf("todo__create")))
                ),
                status = GoalVerificationStatus.INTERRUPTED,
                budgetUsage = BudgetUsageSnapshot(20, 1, 30, 0, 50, 0, 3, 50L, 300_000L),
                providerFingerprint = "fp-OTHER-PROVIDER-A",
                checkpointSchemaVersion = AutonomousTaskCheckpoint.CURRENT_SCHEMA_VERSION
            )
            runBlocking { a.sessionRepository.saveAutonomousCheckpoint(cpA) }
            a.sessionController.resumeRecoverableCheckpoint(cpA)
            runBlocking { withTimeout(25_000L) { a.sessionController.awaitActiveRunForTests() } }

            assertEquals("Provider B HTTP Trap MUST receive 0 hits!", 0, server.hits.get())
            assertEquals("PROVIDER_MISMATCH_BLOCKS_RESUME", a.sessionController.lastAutonomousResult.value?.verification?.unverifiedReasonCode)
            runBlocking { a.sessionRepository.deleteCheckpoint(cpA.taskId) }
        }
    }

    /**
     * Phase 3a of real two-process crash-kill recovery test:
     * Executes a real write into PAOS Notes, records CONFIRMED_SUCCESS in encrypted Room operation ledger,
     * saves an interrupted v2 checkpoint (s1 IN_PROGRESS, s2 PENDING), and persists markers to SharedPreferences.
     * Next, `scripts/e2e-verify.sh` executes `adb shell am force-stop com.paos.phoneagent`!
     */
    @Test
    fun test3a_seedRealCrashWindowBeforeForceStop() {
        val a = app()
        val suffix = System.currentTimeMillis().toString().takeLast(6)
        val noteTitle = "P391_CrashNote_$suffix"
        val todoTitle = "P391_ResumedTodo_$suffix"
        val taskId = "cp-crashkill-$suffix"

        val apps = runBlocking { a.gateway.rescanApps() }
        val notesApp = apps.first { it.appId == "paos.notes" }
        val todoApp = apps.first { it.appId == "paos.todo" }

        // Ensure standard mode with explicit app grants for Notes & Todo
        a.modelRoutingPolicy.update(routingMode = ModelRoutingMode.CLOUD)
        val dummyCfg = ModelProviderConfig("CrashSeed", "http://127.0.0.1:1/v1", "mock-crash", allowInsecureHttpForTests = true, streamingEnabled = false)
        a.modelConfigStore.saveConfig(dummyCfg, "sk-crash-seed-$suffix").getOrThrow()
        val dummyFp = dummyCfg.computeFingerprint()
        grantNotesAndTodo(dummyFp)

        // Execute a REAL write into PAOS Notes via SecureToolExecutor + Room AutonomousOperationLedger!
        val notesTrust = runBlocking {
            a.secureToolExecutor.listAuthorizedTools().first { it.trustRef.appId == "paos.notes" }.trustRef
        }
        val notesGen = runBlocking { a.secureToolExecutor.queryAppInstanceGeneration(notesTrust) }
        assertNotNull("PAOS Notes must expose real instanceGeneration", notesGen)

        val args = buildJsonObject {
            put("title", noteTitle)
            put("content", "Written before simulated process crash")
        }
        val canonicalHash = com.paos.protocol.CanonicalJson.sha256Hex(args)
        val opId = "$taskId#op-1"
        val idemKey = com.paos.agent.core.autonomous.LogicalIdempotencyKeyGenerator.derive(
            callerNamespace = com.paos.agent.core.TrustedCallerPrincipal.localAgent().callerNamespace,
            taskId = taskId,
            logicalOperationId = opId,
            targetGrantScopeKey = notesTrust.grantScopeKey,
            aapToolName = "notes.create",
            canonicalArgsHash = canonicalHash
        )

        // Dispatch real write through real Binder IPC using Full Autonomous auto-approve temporarily? Even cleaner:
        // Execute via SecureToolExecutor with auto-approve or directly record via ledger + real Binder tool call:
        val execRes = runBlocking {
            a.gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.create",
                arguments = args,
                idempotencyKey = idemKey,
                expectedAppInstanceGeneration = notesGen
            )
        }
        assertTrue("Real PAOS Notes write before crash must succeed: $execRes", execRes.envelope.isSuccess)
        val execOutput = execRes.envelope.result?.jsonObject?.get("output")?.jsonObject ?: execRes.envelope.result?.jsonObject
        val createdNoteId = execOutput?.get("noteId")?.jsonPrimitive?.contentOrNull
            ?: execOutput?.get("id")?.jsonPrimitive?.contentOrNull
        assertNotNull("PAOS Notes must return noteId: $execRes", createdNoteId)

        // Durably persist CONFIRMED_SUCCESS in encrypted Room autonomous_operation_records BEFORE "crash"
        val ledger = a.sessionRepository.createOperationLedger()
        runBlocking {
            assertTrue(
                ledger.recordPrepared(
                    com.paos.agent.core.autonomous.AutonomousOperationRecord(
                        taskId = taskId,
                        logicalOperationId = opId,
                        stepId = "s1",
                        operationSequence = 1,
                        targetGrantScopeKey = notesTrust.grantScopeKey,
                        targetAppId = "paos.notes",
                        targetAppName = "PAOS Notes",
                        appInstanceGeneration = notesGen,
                        aapToolName = "notes.create",
                        sideEffect = SideEffect.WRITE,
                        canonicalArgsHash = canonicalHash,
                        idempotencyKey = idemKey,
                        state = AutonomousOperationState.PREPARED
                    )
                )
            )
            assertTrue(ledger.markDispatched(taskId, opId))
            assertTrue(ledger.markConfirmedSuccess(taskId, opId, businessObjectId = createdNoteId, businessRevision = 1))

            // Save v2 checkpoint where step s1 was STILL IN_PROGRESS (crash happened before step s1 checkpoint saved!)
            // AND step s2 is PENDING.
            val cp = AutonomousTaskCheckpoint(
                taskId = taskId,
                conversationId = "conv-crash-$suffix",
                logicalRunId = "auto-crash-$suffix",
                userGoal = "1. Create note $noteTitle\n2. Create todo $todoTitle",
                path = TaskExecutionPath.SLOW,
                plan = TaskPlan(
                    planId = "plan-crash-$suffix",
                    planRevision = 1,
                    goal = "1. Create note $noteTitle\n2. Create todo $todoTitle",
                    steps = listOf(
                        // Intentionally declare 2 suggested tools on s1 so recovery re-enters s1 as PENDING,
                        // proving SecureToolExecutor's Room operation ledger blocks the malicious duplicate notes.create!
                        PlanStep(
                            stepId = "s1",
                            stepGoal = "Create note $noteTitle",
                            status = PlanStepStatus.IN_PROGRESS,
                            suggestedTools = listOf("notes__create", "todo__create")
                        )
                    )
                ),
                status = GoalVerificationStatus.INTERRUPTED,
                evidenceRefs = listOf(
                    TaskEvidenceRef(
                        stepId = "s1",
                        toolCallId = opId,
                        appId = "paos.notes",
                        appName = "PAOS Notes",
                        aapToolName = "notes.create",
                        sideEffect = SideEffect.WRITE,
                        status = "SUCCESS",
                        idempotencyKey = idemKey,
                        writeCommitted = true,
                        appInstanceGeneration = notesGen,
                        targetGrantScopeKey = notesTrust.grantScopeKey,
                        logicalOperationId = opId,
                        businessObjectId = createdNoteId
                    )
                ),
                observedAppInstanceGenerations = mapOf(
                    notesTrust.grantScopeKey to notesGen!!,
                    todoApp.identity.grantScopeKey to (a.secureToolExecutor.queryAppInstanceGeneration(
                        a.secureToolExecutor.listAuthorizedTools().first { it.trustRef.appId == "paos.todo" }.trustRef
                    ) ?: "gen-todo")
                ),
                budgetUsage = BudgetUsageSnapshot(20, 2, 30, 1, 50, 0, 3, 150L, 300_000L),
                providerFingerprint = null, // Will be bound to live loopback mock server in test3b!
                checkpointSchemaVersion = AutonomousTaskCheckpoint.CURRENT_SCHEMA_VERSION,
                nextOperationSequence = 2
            )
            assertTrue(a.sessionRepository.saveAutonomousCheckpoint(cp))
        }

        // Save test handoff markers for post-force-stop process (test3b)
        a.getSharedPreferences(CRASH_TEST_PREFS, Context.MODE_PRIVATE).edit()
            .putString("taskId", taskId)
            .putString("noteTitle", noteTitle)
            .putString("todoTitle", todoTitle)
            .commit()
    }

    /**
     * Phase 3b: Runs in a FRESH Android OS process after `adb shell am force-stop com.paos.phoneagent`!
     * Reloads encrypted checkpoint + encrypted operation ledger from SQLite, runs explicit user resume where
     * the mock LLM maliciously attempts to re-create `noteTitle` AND creates `todoTitle`, and asserts:
     * - REAL PAOS Notes DB has EXACTLY 1 note with `noteTitle` (ZERO duplicates!)
     * - REAL PAOS Todo DB has EXACTLY 1 todo with `todoTitle`!
     */
    @Test
    fun test3b_coldStartRecoverAfterForceStopZeroDuplicateWrite() {
        val a = app()
        val prefs = a.getSharedPreferences(CRASH_TEST_PREFS, Context.MODE_PRIVATE)
        val taskId = prefs.getString("taskId", null)
        val noteTitle = prefs.getString("noteTitle", null)
        val todoTitle = prefs.getString("todoTitle", null)
        assertNotNull("test3a must run before test3b", taskId)
        assertNotNull(noteTitle)
        assertNotNull(todoTitle)

        val mockServer = LoopbackHttpServer { _, body ->
            when {
                body.contains("strict goal verifier") -> 200 to """
                    {"id":"crash-ver","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"goalSatisfied\":true,\"reason\":\"Recovered cleanly without duplicate write\"}"}}]}
                """.trimIndent()
                body.contains("Execute step s1") && !body.contains("\"role\":\"tool\"") -> 200 to """
                    {"id":"crash-rec","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c-dup-note","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"$noteTitle\",\"content\":\"Written before simulated process crash\"}"}},{"id":"c-new-todo","type":"function","function":{"name":"todo__create","arguments":"{\"title\":\"$todoTitle\"}"}}]}}]}
                """.trimIndent()
                else -> 200 to """
                    {"id":"crash-done","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Recovered cleanly."}}]}
                """.trimIndent()
            }
        }

        mockServer.use { server ->
            val cfg = ModelProviderConfig(
                providerName = "CrashRecoverMock",
                baseUrl = server.baseUrl,
                modelId = "mock-crash-recover",
                allowInsecureHttpForTests = true,
                streamingEnabled = false
            )
            a.modelRoutingPolicy.update(routingMode = ModelRoutingMode.CLOUD)
            a.modelConfigStore.saveConfig(cfg, "sk-crash-recover-key").getOrThrow()
            val fp = cfg.computeFingerprint()
            grantNotesAndTodo(fp)

            // Auto-approve write dialogs during automated recovery test
            runBlocking { a.changeExecutionAuthorityLevel(ExecutionAuthorityLevel.AUTO_APPROVE_WRITES).getOrThrow() }

            val loadedCp = runBlocking { a.sessionRepository.loadCheckpoint(taskId!!) }
            assertNotNull("Checkpoint must survive am force-stop in encrypted Room DB!", loadedCp)

            a.sessionController.resumeRecoverableCheckpoint(loadedCp!!)
            runBlocking { withTimeout(25_000L) { a.sessionController.awaitActiveRunForTests() } }

            val resumed = a.sessionController.lastAutonomousResult.value
            assertNotNull(resumed)
            assertTrue(
                "Duplicate write MUST have been blocked by encrypted Room operation ledger! evidence=${resumed!!.evidenceRefs}",
                resumed.evidenceRefs.any { it.status == "DUPLICATE_WRITE_PREVENTED" }
            )

            // Query REAL PAOS Notes & PAOS Todo Room databases via real Binder IPC!
            val apps = runBlocking { a.gateway.rescanApps() }
            val notesApp = apps.first { it.appId == "paos.notes" }
            val todoApp = apps.first { it.appId == "paos.todo" }

            val notesList = runBlocking { a.gateway.callTool("paos.notes", "notes.list", buildJsonObject {}) }
            assertTrue(notesList.envelope.isSuccess)
            val notesOut = notesList.envelope.result?.jsonObject?.get("output")?.jsonObject ?: notesList.envelope.result?.jsonObject
            val matchingNotes = (notesOut?.get("items") as? JsonArray).orEmpty().count {
                it.jsonObject["title"]?.jsonPrimitive?.contentOrNull == noteTitle
            }
            assertEquals("REAL PAOS Notes DB must have EXACTLY 1 note (0 duplicates after force-stop recovery!)", 1, matchingNotes)

            val todosList = runBlocking { a.gateway.callTool("paos.todo", "todo.list", buildJsonObject { put("status", "all") }) }
            assertTrue(todosList.envelope.isSuccess)
            val todosOut = todosList.envelope.result?.jsonObject?.get("output")?.jsonObject ?: todosList.envelope.result?.jsonObject
            val matchingTodos = (todosOut?.get("items") as? JsonArray).orEmpty().count {
                it.jsonObject["title"]?.jsonPrimitive?.contentOrNull == todoTitle
            }
            assertEquals("REAL PAOS Todo DB must have EXACTLY 1 newly resumed todo!", 1, matchingTodos)

            runBlocking {
                a.changeExecutionAuthorityLevel(ExecutionAuthorityLevel.STANDARD).getOrThrow()
                a.sessionRepository.deleteCheckpoint(taskId!!)
            }
        }
    }

    /**
     * Invoked exclusively by `scripts/verify-upgrade-v049.sh` right after a real in-place upgrade
     * from v0.4.9 (versionCode=19, Room v4) to v0.4.9.1 (versionCode=20, Room v5).
     *
     * Verifies on the REAL upgraded app databases:
     * 1. Upgraded app runs as v0.4.9.1 (versionCode=20) with zero crash.
     * 2. Encrypted chat history created on v0.4.9 survived Room MIGRATION_4_5 intact.
     * 3. Notes, Todo, and Calendar data created on v0.4.9 survived intact via real Binder IPC.
     * 4. Long-term memory & proactive repositories open cleanly after upgrade.
     * 5. Legacy v4 PARTIALLY_COMPLETED checkpoint created on v0.4.9 is loaded with schema v1
     *    and REFUSED fail-closed on resume with ZERO external HTTP requests.
     */
    @Test
    fun verifyLiveUpgradedFromV049State() {
        val a = app()
        assertEquals("0.5.0", BuildConfig.VERSION_NAME)
        assertEquals(22, BuildConfig.VERSION_CODE)

        // 1. Real upgraded SessionDatabase (paos_sessions.db) migrated v4 -> v5 & preserved v0.4.9 chat history
        val convs = runBlocking { a.sessionRepository.observeConversations().first() }
        assertTrue("Expected encrypted v0.4.9 conversations to survive upgrade! count=${convs.size}", convs.isNotEmpty())
        val totalMessages = runBlocking { convs.sumOf { a.sessionRepository.loadConversationMessages(it.conversationId).size } }
        assertTrue("Expected encrypted v0.4.9 messages to survive upgrade! total=$totalMessages", totalMessages > 0)

        // 2. Real Notes, Todo, Calendar APPs survived intact and remain accessible via Binder
        val apps = runBlocking { a.gateway.rescanApps() }
        assertTrue(apps.any { it.appId == "paos.notes" })
        assertTrue(apps.any { it.appId == "paos.todo" })
        assertTrue(apps.any { it.appId == "paos.calendar" })

        val notesList = runBlocking { a.gateway.callTool("paos.notes", "notes.list", buildJsonObject {}) }
        assertTrue("notes.list must succeed after upgrade", notesList.envelope.isSuccess)
        val notesOut = notesList.envelope.result?.jsonObject?.get("output")?.jsonObject ?: notesList.envelope.result?.jsonObject
        val notesCount = (notesOut?.get("items") as? JsonArray).orEmpty().size
        assertTrue("Expected v0.4.9 seeded Notes to survive upgrade! notesCount=$notesCount", notesCount > 0)

        val todoList = runBlocking { a.gateway.callTool("paos.todo", "todo.list", buildJsonObject { put("status", "all") }) }
        assertTrue("todo.list must succeed after upgrade", todoList.envelope.isSuccess)
        val todoOut = todoList.envelope.result?.jsonObject?.get("output")?.jsonObject ?: todoList.envelope.result?.jsonObject
        val todoCount = (todoOut?.get("items") as? JsonArray).orEmpty().size
        assertTrue("Expected v0.4.9 seeded Todos to survive upgrade! todoCount=$todoCount", todoCount > 0)

        val calNow = java.time.ZonedDateTime.now(java.time.ZoneId.systemDefault())
        val calStart = calNow.minusDays(7).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val calEnd = calNow.plusDays(14).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val calList = runBlocking {
            a.gateway.callTool(
                "paos.calendar",
                "calendar.list",
                buildJsonObject {
                    put("rangeStart", calStart)
                    put("rangeEnd", calEnd)
                }
            )
        }
        assertTrue("calendar.list must succeed after upgrade: ${calList.envelope.error}", calList.envelope.isSuccess)
        val calOut = calList.envelope.result?.jsonObject?.get("output")?.jsonObject ?: calList.envelope.result?.jsonObject
        val calCount = (calOut?.get("items") as? JsonArray).orEmpty().size
        assertTrue("Expected v0.4.9 seeded Calendar events to survive upgrade! calCount=$calCount", calCount > 0)

        // 3. Long-term memory & proactive repositories open cleanly after upgrade
        runBlocking {
            a.memoryRepository.listAll()
            a.scheduleRepository.listTasks()
        }

        // 4. Legacy v4 checkpoints created on v0.4.9 must have schemaVersion=1 after MIGRATION_4_5,
        //    must NOT be auto-surfaced as resumable, and MUST be refused fail-closed with ZERO HTTP hits!
        val migratedRows = runBlocking { a.sessionDatabase.sessionDao().listNonRedactedCheckpoints() }
        val legacyRows = migratedRows.filter { it.checkpointSchemaVersion < AutonomousTaskCheckpoint.CURRENT_SCHEMA_VERSION }
        assertTrue(
            "Expected at least 1 migrated v4 checkpoint from v0.4.9! rows=${migratedRows.map { it.taskId to it.checkpointSchemaVersion }}",
            legacyRows.isNotEmpty()
        )
        val latestResumable = runBlocking { a.sessionRepository.loadLatestResumableCheckpoint() }
        assertNull("Legacy v4 checkpoints MUST NOT be surfaced by loadLatestResumableCheckpoint()!", latestResumable)

        val loadedLegacy = runBlocking { a.sessionRepository.loadCheckpoint(legacyRows.first().taskId) }
        assertNotNull("Migrated v4 checkpoint should remain decryptable for audit/display", loadedLegacy)
        assertEquals(1, loadedLegacy!!.checkpointSchemaVersion)

        val trap = LoopbackHttpServer { _, _ ->
            200 to """{"id":"trap","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"SHOULD NEVER BE CALLED"}}]}"""
        }
        trap.use { server ->
            val cfg = ModelProviderConfig(
                providerName = "UpgradeLegacyTrap",
                baseUrl = server.baseUrl,
                modelId = "trap-model",
                allowInsecureHttpForTests = true,
                streamingEnabled = false
            )
            a.modelRoutingPolicy.update(routingMode = ModelRoutingMode.CLOUD)
            a.modelConfigStore.saveConfig(cfg, "sk-upgrade-trap").getOrThrow()

            a.sessionController.resumeRecoverableCheckpoint(loadedLegacy)
            runBlocking { withTimeout(25_000L) { a.sessionController.awaitActiveRunForTests() } }

            val res = a.sessionController.lastAutonomousResult.value
            assertNotNull("Expected fail-closed refusal result for legacy v4 checkpoint", res)
            assertEquals(GoalVerificationStatus.FAILED, res!!.verification.status)
            assertEquals("LEGACY_CHECKPOINT_UNSUPPORTED", res.verification.unverifiedReasonCode)
            assertEquals("Legacy v4 checkpoint MUST send ZERO HTTP requests on resume!", 0, server.hits.get())
        }
    }

    /**
     * Phase 3.9.2 Android E2E Closure (T01/T02 on real Room SQLite + T06 on real PAOS Notes Room DB):
     * 1. Corrupts one encrypted row in real `autonomous_operation_records` SQLite table and proves
     *    SessionRepository.createOperationLedger() fails closed (`DECRYPTION_OR_CORRUPTION`) and
     *    blocks checkpoint resume (`OPERATION_LEDGER_UNAVAILABLE`) with ZERO HTTP hits.
     * 2. Executes a 2-step autonomous task creating 2 completely IDENTICAL notes and verifies via
     *    real Binder IPC that `PAOS Notes` Room DB persisted EXACTLY 2 distinct notes.
     */
    @Test
    fun test4_phase392CorruptedLedgerRowFailClosedAndIdenticalArgsNotesInRealRoomDb() {
        val a = app()
        assertEquals("0.5.0", BuildConfig.VERSION_NAME)
        assertEquals(22, BuildConfig.VERSION_CODE)

        val suffix = System.currentTimeMillis().toString().takeLast(5)
        val corruptTaskId = "p392-corrupt-$suffix"
        val ledger = a.sessionRepository.createOperationLedger()

        // 1. Seed a real encrypted operation record into paos_sessions.db, then corrupt its ciphertext directly in SQLite!
        val apps = runBlocking { a.gateway.rescanApps() }
        val notesApp = apps.first { it.appId == "paos.notes" }
        val notesGen = runBlocking { a.gateway.queryLiveAppInstanceGeneration("paos.notes") }!!

        runBlocking {
            assertTrue(
                ledger.recordPrepared(
                    com.paos.agent.core.autonomous.AutonomousOperationRecord(
                        taskId = corruptTaskId,
                        logicalOperationId = "$corruptTaskId#op-1",
                        stepId = "s1",
                        operationSequence = 1,
                        targetGrantScopeKey = notesApp.identity.grantScopeKey,
                        targetAppId = "paos.notes",
                        targetAppName = "PAOS Notes",
                        appInstanceGeneration = notesGen,
                        aapToolName = "notes.create",
                        sideEffect = SideEffect.WRITE,
                        canonicalArgsHash = "hash-corrupt-$suffix",
                        idempotencyKey = "pt2-corrupt-$suffix",
                        state = AutonomousOperationState.CONFIRMED_SUCCESS,
                        businessObjectId = "note-secret-$suffix",
                        businessRevision = 1,
                        statusCode = "SUCCESS"
                    )
                )
            )
        }

        // Corrupt the single encrypted payload row directly in SQLite (simulating disk corruption / tampered ciphertext)
        a.sessionDatabase.openHelper.writableDatabase.execSQL(
            "UPDATE autonomous_operation_records SET encryptedPayload = 'enc:v1:CORRUPTED_CIPHERTEXT' WHERE taskId = ?",
            arrayOf(corruptTaskId)
        )

        val listRes = runBlocking { ledger.listForTask(corruptTaskId) }
        assertTrue("Corrupted row MUST return Failure, NEVER emptyList! got=$listRes", listRes is LedgerReadResult.Failure)
        assertEquals(LedgerErrorKind.DECRYPTION_OR_CORRUPTION, (listRes as LedgerReadResult.Failure).kind)

        val findRes = runBlocking { ledger.findByLogicalOperationId(corruptTaskId, "$corruptTaskId#op-1") }
        assertTrue("Corrupted single lookup MUST return Failure, NEVER null! got=$findRes", findRes is LedgerReadResult.Failure)

        // Verify checkpoint resume fails closed (OPERATION_LEDGER_UNAVAILABLE) with ZERO HTTP hits!
        val trapServer = LoopbackHttpServer { _, _ ->
            200 to """{"id":"trap","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"NEVER"}}]}"""
        }
        trapServer.use { srv ->
            val cfg = ModelProviderConfig("CorruptTrap", srv.baseUrl, "trap-m", allowInsecureHttpForTests = true, streamingEnabled = false)
            a.modelRoutingPolicy.update(routingMode = ModelRoutingMode.CLOUD)
            a.modelConfigStore.saveConfig(cfg, "sk-p392-corrupt-trap").getOrThrow()
            val fp = cfg.computeFingerprint()
            grantNotesAndTodo(fp)

            val cp = AutonomousTaskCheckpoint(
                taskId = corruptTaskId,
                conversationId = "conv-corrupt-$suffix",
                logicalRunId = "run-corrupt-$suffix",
                userGoal = "1. Create note\n2. Create todo",
                path = TaskExecutionPath.SLOW,
                plan = TaskPlan(
                    "p-corrupt", 1, "Goal",
                    listOf(
                        PlanStep("s1", "Create note", status = PlanStepStatus.COMPLETED, suggestedTools = listOf("notes__create")),
                        PlanStep("s2", "Create todo", dependencies = listOf("s1"), status = PlanStepStatus.PENDING, suggestedTools = listOf("todo__create"))
                    )
                ),
                status = GoalVerificationStatus.INTERRUPTED,
                observedAppInstanceGenerations = mapOf(notesApp.identity.grantScopeKey to notesGen),
                budgetUsage = BudgetUsageSnapshot(20, 1, 30, 1, 50, 0, 3, 100L, 300_000L),
                providerFingerprint = fp,
                checkpointSchemaVersion = AutonomousTaskCheckpoint.CURRENT_SCHEMA_VERSION,
                nextOperationSequence = 2
            )
            runBlocking { a.sessionRepository.saveAutonomousCheckpoint(cp) }
            a.sessionController.resumeRecoverableCheckpoint(cp)
            runBlocking { withTimeout(25_000L) { a.sessionController.awaitActiveRunForTests() } }

            val blocked = a.sessionController.lastAutonomousResult.value!!
            assertEquals(GoalVerificationStatus.FAILED, blocked.verification.status)
            assertEquals("OPERATION_LEDGER_UNAVAILABLE", blocked.verification.unverifiedReasonCode)
            assertEquals("Corrupted ledger MUST send ZERO HTTP hits on resume!", 0, srv.hits.get())
        }

        // Clean up corrupted test row so subsequent tests stay spotless
        a.sessionDatabase.openHelper.writableDatabase.execSQL(
            "DELETE FROM autonomous_operation_records WHERE taskId = ?",
            arrayOf(corruptTaskId)
        )
        runBlocking { a.sessionRepository.deleteCheckpoint(corruptTaskId) }

        // 2. Real PAOS Notes Room DB test for T06: 2 distinct steps creating 2 completely IDENTICAL notes -> count == 2!
        val identicalTitle = "P392_Identical_Note_$suffix"
        val identicalBody = "ExactSameContent_$suffix"
        val dupServer = LoopbackHttpServer { _, body ->
            when {
                body.contains("strict goal verifier") -> 200 to """{"id":"v","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"goalSatisfied\":true,\"reason\":\"2 identical notes created\"}"}}]}"""
                body.contains("Output ONLY a valid JSON object") -> 200 to """{"id":"p","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"goal\":\"创建2条完全相同的笔记\",\"steps\":[{\"stepId\":\"s1\",\"stepGoal\":\"Create first identical note\",\"dependencies\":[],\"suggestedTools\":[\"notes__create\"]},{\"stepId\":\"s2\",\"stepGoal\":\"Create second identical note\",\"dependencies\":[\"s1\"],\"suggestedTools\":[\"notes__create\"]}]}"}}]}"""
                body.contains("Execute step s1:") && !body.contains("\"role\":\"tool\"") -> 200 to """{"id":"s1","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"id1","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"$identicalTitle\",\"content\":\"$identicalBody\"}"}}]}}]}"""
                body.contains("Execute step s2:") && !body.contains("\"role\":\"tool\"") -> 200 to """{"id":"s2","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"id2","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"$identicalTitle\",\"content\":\"$identicalBody\"}"}}]}}]}"""
                else -> 200 to """{"id":"ok","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Done"}}]}"""
            }
        }
        dupServer.use { srv ->
            val cfg = ModelProviderConfig("IdenticalNotesMock", srv.baseUrl, "mock-dup", allowInsecureHttpForTests = true, streamingEnabled = false)
            a.modelRoutingPolicy.update(routingMode = ModelRoutingMode.CLOUD)
            a.modelConfigStore.saveConfig(cfg, "sk-p392-identical").getOrThrow()
            val fp = cfg.computeFingerprint()
            grantNotesAndTodo(fp)
            runBlocking { a.changeExecutionAuthorityLevel(ExecutionAuthorityLevel.AUTO_APPROVE_WRITES).getOrThrow() }

            a.sessionController.startNewChat()
            a.sessionController.sendMessage("1. 创建2条完全相同的笔记：$identicalTitle\n2. 确认完成")
            runBlocking { withTimeout(25_000L) { a.sessionController.awaitActiveRunForTests() } }

            val res = a.sessionController.lastAutonomousResult.value!!
            assertEquals("Expected COMPLETED, got ${res.verification}", GoalVerificationStatus.COMPLETED, res.verification.status)

            val notesList = runBlocking { a.gateway.callTool("paos.notes", "notes.list", buildJsonObject {}) }
            assertTrue(notesList.envelope.isSuccess)
            val notesOut = notesList.envelope.result?.jsonObject?.get("output")?.jsonObject ?: notesList.envelope.result?.jsonObject
            val exactMatches = (notesOut?.get("items") as? JsonArray).orEmpty().count {
                it.jsonObject["title"]?.jsonPrimitive?.contentOrNull == identicalTitle
            }
            assertEquals("REAL PAOS Notes Room DB MUST contain EXACTLY 2 identical notes!", 2, exactMatches)

            runBlocking { a.changeExecutionAuthorityLevel(ExecutionAuthorityLevel.STANDARD).getOrThrow() }
        }
    }

    /**
     * Phase 3.10 Real Android Room DB & Binder E2E:
     * 1. Same-step excess duplicate write protection: user requests 1 note, model erroneously emits 3 identical
     *    `notes.create` calls in the SAME step (even under AUTO_APPROVE_WRITES!) -> 1st succeeds automatically,
     *    2nd & 3rd trigger non-auto-approvable `isAdditionalDuplicateWarning` (rejected) -> REAL `PAOS Notes`
     *    Room DB contains EXACTLY 1 note!
     * 2. Multi-turn verified `BusinessObjectReference` follow-up: Turn 1 creates a real Todo in `PAOS Todo` Room DB;
     *    Turn 2 ("把刚才创建的那个待办标记为已完成") receives exact `todoId` in context and marks THAT todo completed!
     */
    @Test
    fun test5_phase310ExcessSameStepDuplicateNotesBlockedAndMultiTurnTodoFollowUp() {
        val a = app()
        assertEquals("0.5.0", BuildConfig.VERSION_NAME)
        assertEquals(22, BuildConfig.VERSION_CODE)
        val suffix = System.currentTimeMillis().toString().takeLast(6)
        val singleTitle = "P310_Single_Note_$suffix"
        val singleBody = "OnlyOneAllowed_$suffix"
        val followUpTodoTitle = "P310_FollowUp_Todo_$suffix"
        val observedContextTodoId = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val excessWarningsRejected = java.util.concurrent.atomic.AtomicInteger(0)

        val server = LoopbackHttpServer { _, body ->
            when {
                body.contains(singleTitle) && !body.contains("\"role\":\"tool\"") ->
                    200 to """{"id":"dup3","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[
                        {"id":"n1","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"$singleTitle\",\"content\":\"$singleBody\"}"}},
                        {"id":"n2","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"$singleTitle\",\"content\":\"$singleBody\"}"}},
                        {"id":"n3","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"$singleTitle\",\"content\":\"$singleBody\"}"}}
                    ]}}]}"""
                // Check Turn 2 BEFORE Turn 1 because Turn 2 carries Turn 1 in multi-turn sessionHistory!
                body.contains("把刚才创建的那个待办标记为已完成") && !body.contains("\"role\":\"tool\"") -> {
                    val m = Regex("objectId=([A-Za-z0-9._-]+)").find(body)
                    val extractedId = m?.groupValues?.getOrNull(1)
                    observedContextTodoId.set(extractedId)
                    if (extractedId != null) {
                        200 to """{"id":"t2","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[
                            {"id":"tc-t2","type":"function","function":{"name":"todo__complete","arguments":"{\"todoId\":\"$extractedId\"}"}}
                        ]}}]}"""
                    } else {
                        200 to """{"id":"t2-miss","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Missing todoId in context"}}]}"""
                    }
                }
                body.contains("创建待办：$followUpTodoTitle") && !body.contains("\"role\":\"tool\"") ->
                    200 to """{"id":"t1","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[
                        {"id":"tc-t1","type":"function","function":{"name":"todo__create","arguments":"{\"title\":\"$followUpTodoTitle\",\"priority\":\"high\"}"}}
                    ]}}]}"""
                else -> 200 to """{"id":"done","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Done"}}]}"""
            }
        }

        server.use { srv ->
            val cfg = ModelProviderConfig("Phase310Mock", srv.baseUrl, "mock-p310", allowInsecureHttpForTests = true, streamingEnabled = false)
            a.modelRoutingPolicy.update(routingMode = ModelRoutingMode.CLOUD)
            a.modelConfigStore.saveConfig(cfg, "sk-p310-e2e-key").getOrThrow()
            val fp = cfg.computeFingerprint()
            grantNotesAndTodo(fp)
            runBlocking { a.changeExecutionAuthorityLevel(ExecutionAuthorityLevel.AUTO_APPROVE_WRITES).getOrThrow() }

            // 1. Excess same-step duplicate note writes under AUTO_APPROVE_WRITES:
            // Auto-watcher rejects any duplicate-warning modal (proving AUTO_APPROVE_WRITES did NOT auto-approve them!).
            val seenApprovalIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())
            val watcherJob = CoroutineScope(Dispatchers.IO).launch {
                while (true) {
                    val pending = a.sessionController.pendingApproval.value
                    if (pending != null && pending.request.isAdditionalDuplicateWarning &&
                        seenApprovalIds.add(pending.request.approvalId)
                    ) {
                        excessWarningsRejected.incrementAndGet()
                        a.sessionController.resolveApproval(approved = false)
                    }
                    delay(25)
                }
            }
            try {
                a.sessionController.startNewChat()
                a.sessionController.sendMessage("帮我创建一条笔记，标题为“$singleTitle”")
                runBlocking { withTimeout(25_000L) { a.sessionController.awaitActiveRunForTests() } }
            } finally {
                watcherJob.cancel()
            }

            assertEquals(
                "2nd and 3rd excess same-step identical writes MUST pause for explicit duplicate warning even in AUTO_APPROVE_WRITES!",
                2,
                excessWarningsRejected.get()
            )
            val notesList = runBlocking { a.gateway.callTool("paos.notes", "notes.list", buildJsonObject {}) }
            assertTrue(notesList.envelope.isSuccess)
            val notesOut = notesList.envelope.result?.jsonObject?.get("output")?.jsonObject ?: notesList.envelope.result?.jsonObject
            val actualCount = (notesOut?.get("items") as? JsonArray).orEmpty().count {
                it.jsonObject["title"]?.jsonPrimitive?.contentOrNull == singleTitle
            }
            assertEquals("REAL PAOS Notes Room DB MUST contain EXACTLY 1 note (zero silent excess duplicates)!", 1, actualCount)

            // 2. Multi-turn BusinessObjectReference resolution against REAL PAOS Todo Room DB!
            a.sessionController.startNewChat()
            a.sessionController.sendMessage("创建待办：$followUpTodoTitle")
            runBlocking { withTimeout(25_000L) { a.sessionController.awaitActiveRunForTests() } }
            assertEquals(GoalVerificationStatus.COMPLETED, a.sessionController.lastAutonomousResult.value?.verification?.status)

            a.sessionController.sendMessage("把刚才创建的那个待办标记为已完成")
            runBlocking { withTimeout(25_000L) { a.sessionController.awaitActiveRunForTests() } }
            val resolvedTodoId = observedContextTodoId.get()
            assertNotNull("Turn 2 MUST receive verified objectId from Turn 1 in UNTRUSTED_RECENT_BUSINESS_OBJECTS_REFERENCE_ONLY!", resolvedTodoId)
            assertEquals(GoalVerificationStatus.COMPLETED, a.sessionController.lastAutonomousResult.value?.verification?.status)

            val todosList = runBlocking { a.gateway.callTool("paos.todo", "todo.list", buildJsonObject {}) }
            assertTrue(todosList.envelope.isSuccess)
            val todosOut = todosList.envelope.result?.jsonObject?.get("output")?.jsonObject ?: todosList.envelope.result?.jsonObject
            val completedTarget = (todosOut?.get("items") as? JsonArray).orEmpty().firstOrNull {
                it.jsonObject["todoId"]?.jsonPrimitive?.contentOrNull == resolvedTodoId
            }
            assertNotNull("Target todo $resolvedTodoId must exist in PAOS Todo Room DB", completedTarget)
            val statusStr = completedTarget!!.jsonObject["status"]?.jsonPrimitive?.contentOrNull
            assertEquals("Target todo MUST be marked completed via multi-turn context!", "completed", statusStr)

            runBlocking { a.changeExecutionAuthorityLevel(ExecutionAuthorityLevel.STANDARD).getOrThrow() }
        }
    }

    companion object {
        private const val CRASH_TEST_PREFS = "paos_p391_crash_e2e_prefs"
    }
}
