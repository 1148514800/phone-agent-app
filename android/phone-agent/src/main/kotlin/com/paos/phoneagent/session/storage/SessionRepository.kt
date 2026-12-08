package com.paos.phoneagent.session.storage

import androidx.room.withTransaction
import com.paos.agent.core.ToolExecutionRecord
import com.paos.protocol.SideEffect
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.time.Instant

data class ConversationSummary(
    val conversationId: String,
    val title: String,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val providerFingerprint: String?
)

data class PersistedChatMessage(
    val messageId: String,
    val conversationId: String,
    val isUser: Boolean,
    val content: String,
    val createdAtEpochMs: Long,
    val messageStatus: String,
    val hasUncertainWrite: Boolean,
    val noticeCode: String?,
    val toolRecords: List<ToolExecutionRecord>
)

/**
 * Local encrypted session history repository (Phase 3.4 Section 6).
 *
 * Security invariants:
 * - All conversation titles and chat message bodies are encrypted via AndroidKeyStore AES-256-GCM
 *   before touching SQLite (zero plaintext private bodies in `paos_sessions.db`).
 * - Never stores API keys, full tool arguments, raw tool outputs, or hidden reasoning.
 * - Deleting conversations NEVER clears the global `PendingWriteJournal`.
 * - Loaded history is strictly display-only; caller MUST NEVER feed persisted history back as
 *   trusted tool-output model context across restarts or provider switches.
 */
class SessionRepository(
    private val database: SessionDatabase,
    private val cipher: ChatContentCipher
) {
    private val dao = database.sessionDao()

    fun observeConversations(): Flow<List<ConversationSummary>> =
        dao.observeAllConversations().map { rows ->
            rows.map { row ->
                ConversationSummary(
                    conversationId = row.conversationId,
                    title = cipher.decrypt(row.encryptedTitle, titleAad(row.conversationId))
                        ?.ifBlank { DEFAULT_FALLBACK_TITLE }
                        ?: DEFAULT_FALLBACK_TITLE,
                    createdAtEpochMs = row.createdAtEpochMs,
                    updatedAtEpochMs = row.updatedAtEpochMs,
                    providerFingerprint = row.providerFingerprint
                )
            }
        }

    suspend fun markInterruptedOnStartup(): Int = dao.markInterruptedStreamingMessages()

    suspend fun createConversation(
        conversationId: String,
        rawTitle: String,
        providerFingerprint: String?,
        nowEpochMs: Long = System.currentTimeMillis()
    ): ConversationSummary {
        val cleanTitle = deriveCompactTitle(rawTitle)
        val encryptedTitle = cipher.encrypt(cleanTitle, titleAad(conversationId))
        dao.upsertConversation(
            ConversationEntity(
                conversationId = conversationId,
                encryptedTitle = encryptedTitle,
                createdAtEpochMs = nowEpochMs,
                updatedAtEpochMs = nowEpochMs,
                providerFingerprint = providerFingerprint
            )
        )
        return ConversationSummary(
            conversationId = conversationId,
            title = cleanTitle,
            createdAtEpochMs = nowEpochMs,
            updatedAtEpochMs = nowEpochMs,
            providerFingerprint = providerFingerprint
        )
    }

    suspend fun saveMessageAndTools(
        conversationId: String,
        messageId: String,
        isUser: Boolean,
        content: String,
        messageStatus: String,
        hasUncertainWrite: Boolean = false,
        noticeCode: String? = null,
        runId: String = "",
        toolRecords: List<ToolExecutionRecord> = emptyList(),
        providerFingerprint: String? = null,
        nowEpochMs: Long = System.currentTimeMillis()
    ) {
        val encContent = cipher.encrypt(content, messageAad(conversationId, messageId))
        database.withTransaction {
            val existing = dao.getConversation(conversationId)
            if (existing == null) {
                val title = deriveCompactTitle(content)
                dao.upsertConversation(
                    ConversationEntity(
                        conversationId = conversationId,
                        encryptedTitle = cipher.encrypt(title, titleAad(conversationId)),
                        createdAtEpochMs = nowEpochMs,
                        updatedAtEpochMs = nowEpochMs,
                        providerFingerprint = providerFingerprint
                    )
                )
            } else {
                dao.touchConversation(conversationId, nowEpochMs, providerFingerprint)
            }

            dao.insertMessage(
                ChatMessageEntity(
                    messageId = messageId,
                    conversationId = conversationId,
                    role = if (isUser) "user" else "assistant",
                    encryptedContent = encContent,
                    createdAtEpochMs = nowEpochMs,
                    messageStatus = messageStatus,
                    hasUncertainWrite = hasUncertainWrite,
                    noticeCode = noticeCode
                )
            )

            if (toolRecords.isNotEmpty()) {
                dao.insertToolSummaries(
                    toolRecords.map { rec ->
                        ToolExecutionSummaryEntity(
                            conversationId = conversationId,
                            messageId = messageId,
                            runId = runId.ifBlank { "history" },
                            toolCallId = rec.toolCallId,
                            appId = rec.appId,
                            appName = rec.appName,
                            toolName = rec.aapToolName,
                            sideEffect = rec.sideEffect.name,
                            status = rec.status,
                            durationMs = rec.durationMs,
                            outcomeUncertain = rec.outcomeUncertain,
                            cloudEgressBlocked = rec.cloudEgressBlocked,
                            deviceName = rec.deviceName,
                            createdAtEpochMs = nowEpochMs
                        )
                    }
                )
            }
        }
    }

    suspend fun loadConversationMessages(conversationId: String): List<PersistedChatMessage> {
        val msgRows = dao.getMessagesForConversation(conversationId)
        val toolRowsByMsg = dao.getToolSummariesForConversation(conversationId).groupBy { it.messageId }
        return msgRows.map { row ->
            val decrypted = cipher.decrypt(row.encryptedContent, messageAad(conversationId, row.messageId)).orEmpty()
            val tools = toolRowsByMsg[row.messageId].orEmpty().map { t ->
                ToolExecutionRecord(
                    toolCallId = t.toolCallId,
                    appId = t.appId,
                    appName = t.appName,
                    aapToolName = t.toolName,
                    modelAlias = t.toolName,
                    sideEffect = runCatching { SideEffect.valueOf(t.sideEffect) }.getOrDefault(SideEffect.READ_ONLY),
                    argumentKeys = emptyList(),
                    status = t.status,
                    outcomeUncertain = t.outcomeUncertain,
                    cloudEgressBlocked = t.cloudEgressBlocked,
                    durationMs = t.durationMs,
                    timestampIso = Instant.ofEpochMilli(t.createdAtEpochMs).toString(),
                    deviceName = t.deviceName
                )
            }
            PersistedChatMessage(
                messageId = row.messageId,
                conversationId = row.conversationId,
                isUser = row.role == "user",
                content = decrypted,
                createdAtEpochMs = row.createdAtEpochMs,
                messageStatus = row.messageStatus,
                hasUncertainWrite = row.hasUncertainWrite,
                noticeCode = row.noticeCode,
                toolRecords = tools
            )
        }
    }

    suspend fun renameConversation(conversationId: String, newTitle: String) {
        val clean = deriveCompactTitle(newTitle)
        val enc = cipher.encrypt(clean, titleAad(conversationId))
        dao.updateConversationTitle(conversationId, enc, System.currentTimeMillis())
    }

    suspend fun deleteConversation(conversationId: String) {
        dao.deleteConversation(conversationId)
    }

    suspend fun clearAllConversations() {
        dao.deleteAllConversations()
    }

    private fun titleAad(conversationId: String): String = "conv:$conversationId:title"
    private fun messageAad(conversationId: String, messageId: String): String = "msg:$conversationId:$messageId"

    companion object {
        const val MAX_TITLE_CHARS = 36
        const val DEFAULT_FALLBACK_TITLE = "Chat"

        fun deriveCompactTitle(raw: String): String {
            val singleLine = raw.replace(Regex("\\s+"), " ").trim()
            if (singleLine.isEmpty()) return DEFAULT_FALLBACK_TITLE
            return if (singleLine.length <= MAX_TITLE_CHARS) {
                singleLine
            } else {
                singleLine.take(MAX_TITLE_CHARS - 1).trimEnd() + "…"
            }
        }
    }
}
