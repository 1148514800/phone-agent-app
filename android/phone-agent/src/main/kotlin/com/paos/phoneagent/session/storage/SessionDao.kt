package com.paos.phoneagent.session.storage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface SessionDao {
    @Query("SELECT * FROM conversations ORDER BY updatedAtEpochMs DESC")
    fun observeAllConversations(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations ORDER BY updatedAtEpochMs DESC")
    suspend fun listAllConversations(): List<ConversationEntity>

    @Query("SELECT * FROM conversations WHERE conversationId = :conversationId LIMIT 1")
    suspend fun getConversation(conversationId: String): ConversationEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConversation(conversation: ConversationEntity)

    @Query("UPDATE conversations SET encryptedTitle = :encryptedTitle, updatedAtEpochMs = :updatedAtEpochMs WHERE conversationId = :conversationId")
    suspend fun updateConversationTitle(conversationId: String, encryptedTitle: String, updatedAtEpochMs: Long)

    @Query("UPDATE conversations SET updatedAtEpochMs = :updatedAtEpochMs, providerFingerprint = COALESCE(:providerFingerprint, providerFingerprint) WHERE conversationId = :conversationId")
    suspend fun touchConversation(conversationId: String, updatedAtEpochMs: Long, providerFingerprint: String?)

    @Query("DELETE FROM conversations WHERE conversationId = :conversationId")
    suspend fun deleteConversation(conversationId: String)

    @Query("DELETE FROM conversations")
    suspend fun deleteAllConversations()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: ChatMessageEntity)

    @Query("SELECT * FROM chat_messages WHERE conversationId = :conversationId ORDER BY createdAtEpochMs ASC, messageId ASC")
    suspend fun getMessagesForConversation(conversationId: String): List<ChatMessageEntity>

    @Query("SELECT * FROM chat_messages WHERE messageId = :messageId LIMIT 1")
    suspend fun getMessageById(messageId: String): ChatMessageEntity?

    @Query("SELECT * FROM chat_messages WHERE role = 'assistant' AND redactedByRevocation = 0")
    suspend fun listNonRedactedAssistantMessages(): List<ChatMessageEntity>

    @Query(
        "UPDATE chat_messages SET encryptedContent = :encryptedContent, messageStatus = 'REDACTED', " +
            "noticeCode = :noticeCode, redactedByRevocation = 1 WHERE messageId = :messageId"
    )
    suspend fun redactMessage(messageId: String, encryptedContent: String, noticeCode: String)

    @Query(
        "UPDATE chat_messages SET encryptedContent = :encryptedContent, messageStatus = 'REDACTED', " +
            "noticeCode = :noticeCode, redactedByRevocation = 1 " +
            "WHERE messageId = :messageId AND conversationId = :conversationId"
    )
    suspend fun forceRedactMessage(
        conversationId: String,
        messageId: String,
        encryptedContent: String,
        noticeCode: String
    ): Int

    @Query(
        "UPDATE chat_messages SET messageStatus = :newStatus, encryptedContent = :encryptedContent " +
            "WHERE messageId = :messageId AND messageStatus = 'STREAMING' AND redactedByRevocation = 0"
    )
    suspend fun finalizeStreamingMessage(messageId: String, newStatus: String, encryptedContent: String): Int

    @Query("UPDATE chat_messages SET messageStatus = 'INTERRUPTED' WHERE messageStatus = 'STREAMING'")
    suspend fun markInterruptedStreamingMessages(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDeletedTombstone(tombstone: DeletedConversationEntity)

    @Query("SELECT COUNT(*) FROM deleted_conversations WHERE conversationId = :conversationId")
    suspend fun isConversationDeleted(conversationId: String): Int

    @Query("SELECT conversationId FROM conversations")
    suspend fun listAllConversationIds(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertToolSummaries(summaries: List<ToolExecutionSummaryEntity>)

    @Query("SELECT * FROM tool_execution_summaries WHERE conversationId = :conversationId ORDER BY id ASC")
    suspend fun getToolSummariesForConversation(conversationId: String): List<ToolExecutionSummaryEntity>
}
