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

    @Query("UPDATE chat_messages SET messageStatus = 'INTERRUPTED' WHERE messageStatus = 'STREAMING'")
    suspend fun markInterruptedStreamingMessages(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertToolSummaries(summaries: List<ToolExecutionSummaryEntity>)

    @Query("SELECT * FROM tool_execution_summaries WHERE conversationId = :conversationId ORDER BY id ASC")
    suspend fun getToolSummariesForConversation(conversationId: String): List<ToolExecutionSummaryEntity>
}
