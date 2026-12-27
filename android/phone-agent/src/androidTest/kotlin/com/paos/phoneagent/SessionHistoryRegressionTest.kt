package com.paos.phoneagent

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.agent.core.PersistedRemoteOpRecord
import com.paos.agent.core.ToolExecutionRecord
import com.paos.gateway.SharedPrefsRemoteOperationLedger
import com.paos.agent.core.autonomous.AutonomousOperationRecord
import com.paos.agent.core.autonomous.AutonomousOperationState
import com.paos.agent.core.autonomous.LedgerReadResult
import com.paos.phoneagent.session.storage.ChatContentCipher
import com.paos.phoneagent.session.storage.SessionDatabase
import com.paos.phoneagent.session.storage.SessionRepository
import com.paos.protocol.SideEffect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SessionHistoryRegressionTest {
    private val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
    private val db = SessionDatabase.createInMemory(app)
    private var decryptions = 0
    private val repo = SessionRepository(db, object : ChatContentCipher by app.chatContentCipher {
        override fun decrypt(ciphertext: String, aad: String): String? {
            decryptions++
            return app.chatContentCipher.decrypt(ciphertext, aad)
        }
    })

    @After fun close() = db.close()

    @Test fun remoteLedgerRemovesOnlyRejectedOperationAndPreservesCorruptStorage() {
        val fixtureName = "receipt-fixture-${java.util.UUID.randomUUID()}"
        try {
            val fixture = app.getSharedPreferences(fixtureName, Context.MODE_PRIVATE)
            val isolated = object : ContextWrapper(app) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int) = fixture
            }
            val remote = SharedPrefsRemoteOperationLedger(isolated)
            val first = PersistedRemoteOpRecord(
                "peer", "device", "cert", "scope", "books.create", "key", "args", "tool", true, "APPROVED_IN_FLIGHT"
            )
            val other = first.copy(targetGrantScopeKey = "other")
            assertTrue(remote.save(first))
            assertTrue(remote.save(other))
            remote.remove("peer", "scope", "books.create", "key")
            assertNull(remote.find("peer", "scope", "books.create", "key"))
            assertEquals(other, remote.find("peer", "other", "books.create", "key"))
            val key = fixture.all.keys.single()
            assertTrue(fixture.edit().putString(key, "{").commit())
            assertTrue(runCatching { remote.find("peer", "other", "books.create", "key") }.isFailure)
            assertFalse(remote.save(first))
            remote.revokeForDevice("device")
            assertEquals("{", fixture.getString(key, null))
        } finally {
            app.deleteSharedPreferences(fixtureName)
        }
    }

    @Test fun pendingOperationSurvivesReopeningTheLedgerAndConflictingPreparation() = runBlocking {
        val op = AutonomousOperationRecord(
            taskId = "t", logicalOperationId = "op", stepId = "s", operationSequence = 1,
            targetGrantScopeKey = "fixture-scope", targetAppId = "sample.books", targetAppName = "Books",
            aapToolName = "books.create", sideEffect = SideEffect.WRITE, canonicalArgsHash = "hash",
            idempotencyKey = "original-operation", state = AutonomousOperationState.PREPARED
        )
        val ledger = repo.createOperationLedger()
        assertTrue(ledger.recordPrepared(op))
        assertTrue(ledger.markDispatched("t", "op"))
        assertFalse(ledger.recordPrepared(op.copy(idempotencyKey = "late-operation")))
        assertTrue(ledger.markOutcomeUnknown("t", "op"))
        val reopened = repo.createOperationLedger()
        assertFalse(reopened.recordPrepared(op))
        val original = (reopened.findByIdempotencyKey(op.idempotencyKey) as LedgerReadResult.Success).value
        assertEquals(AutonomousOperationState.OUTCOME_UNKNOWN, original?.state)
        assertTrue(reopened.markConfirmedSuccess("t", "op", "object-1", 1))
        assertFalse(reopened.markOutcomeUnknown("t", "op"))
        assertEquals(1, (reopened.listForTask("t") as LedgerReadResult.Success).value.size)
    }

    @Test fun resavingMessageReplacesToolsWithoutLosingHistory() = runBlocking {
        val tool = ToolExecutionRecord("c", "app", "App", "app.list", "app__list", SideEffect.READ_ONLY, emptyList(), "SUCCESS")
        repo.createConversation("parent", "Original", null, 1L)
        repeat(2) { i ->
            assertTrue(repo.saveMessageAndTools("parent", "reply", false, "text", "COMPLETED",
                toolRecords = listOf(tool), nowEpochMs = 2L + i))
        }
        val summary = repo.createConversation("parent", "New title", null, 5L)
        assertEquals(1L, summary.createdAtEpochMs)
        val message = repo.loadConversationMessages("parent").single()
        assertEquals(2L, message.createdAtEpochMs)
        assertEquals("c", message.toolRecords.single().toolCallId)
        assertFalse(repo.saveMessageAndTools("parent", "reply", false, "late", "STREAMING"))
        assertFalse(repo.saveMessageAndTools("other", "reply", false, "wrong", "COMPLETED"))
        assertNull(db.sessionDao().getConversation("other"))
        repo.clearAllConversations()
        assertFalse(repo.saveMessageAndTools("parent", "later", true, "late", "COMPLETED"))
        assertTrue(runCatching { repo.createConversation("parent", "late", null) }.isFailure)
    }

    @Test fun streamFinalizationChecksConversationBeforeChangingData() = runBlocking {
        repo.createConversation("other", "Other", null)
        assertTrue(repo.saveMessageAndTools("parent", "reply", false, "initial", "STREAMING"))
        assertFalse(repo.finalizeStreamingMessage("other", "reply", "CANCELLED", "wrong"))
        assertFalse(repo.finalizeStreamingMessage("parent", "reply", "REDACTED", "must not persist"))
        assertTrue(repo.finalizeStreamingMessage("parent", "reply", "CANCELLED", "partial"))
        assertEquals("partial", repo.loadConversationMessages("parent").single().content)
    }

    @Test fun revocationScrubsOnlyAffectedHistoryAndRejectsLateContent() = runBlocking {
        for (id in listOf("m:r1", "m:r2", "m2:r1", "m")) {
            assertTrue(repo.saveMessageAndTools("c", id, false, "private", "COMPLETED", memoryProvenanceTokens = setOf(id)))
        }
        assertTrue(repo.saveMessageAndTools("c", "stream", false, "partial", "STREAMING"))
        assertTrue(repo.saveMessageAndTools("c", "cloud", false, "private", "COMPLETED", egressGrantKeys = setOf("gone")))
        val cleaned = repo.redactDerivedHistoryForRevokedMemory("m", 1)
        assertEquals(setOf("m:r1", "m", "stream"), cleaned.redactedMessageIds)
        assertEquals(setOf("cloud"), repo.redactDerivedHistoryForRevokedGrants(setOf("gone"), emptySet()).redactedMessageIds)
        assertFalse(repo.saveMessageAndTools("c", "stream", false, "late", "COMPLETED"))
        assertTrue(repo.saveMessageAndTools("c", "stream", false, "late", "REDACTED"))
        val messages = repo.loadConversationMessages("c")
        assertEquals(setOf("m:r2", "m2:r1"), messages.filter { it.content.isNotEmpty() }.map { it.messageId }.toSet())
        val row = db.sessionDao().getMessageById("stream")!!
        assertEquals("", app.chatContentCipher.decrypt(row.encryptedContent, "msg:c:stream"))
    }

    @Test fun touchingHistoryDoesNotDecryptUnchangedTitlesAgain(): Unit = runBlocking {
        repeat(120) { repo.createConversation("c$it", "Title $it", null, it.toLong()) }
        var touched = false
        var renamed = false
        withTimeout(15_000) {
            repo.observeConversations().onEach { rows ->
                assertEquals(120, rows.size)
                if (!touched) {
                    assertEquals(120, decryptions)
                    touched = true
                    db.sessionDao().touchConversation("c0", 500L, null)
                } else if (!renamed && rows.first().conversationId == "c0") {
                    assertEquals(120, decryptions)
                    renamed = true
                    assertTrue(repo.renameConversation("c0", "Renamed"))
                }
            }.first { it.first().title == "Renamed" }
        }
        assertEquals(121, decryptions)
    }
}
