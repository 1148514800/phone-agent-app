package com.paos.phoneagent.session.storage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

// Revocation never needs message bodies or the potentially much larger encrypted checkpoints.
data class MessageProvenance(
    val messageId: String, val conversationId: String, val messageStatus: String, val provenanceVersion: Int,
    val egressGrantKeysCsv: String, val usedOneTimeEgress: Boolean, val memoryProvenanceCsv: String
)

data class CheckpointProvenance(
    val taskId: String, val conversationId: String, val checkpointSchemaVersion: Int,
    val egressGrantKeysCsv: String, val usedOneTimeEgress: Boolean,
    val memoryProvenanceCsv: String, val usedOneTimeMemory: Boolean
)

@Dao
interface SessionDao {
    @Query("SELECT * FROM conversations ORDER BY updatedAtEpochMs DESC")
    fun observeAllConversations(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations ORDER BY updatedAtEpochMs DESC")
    suspend fun listAllConversations(): List<ConversationEntity>

    @Query("SELECT * FROM conversations WHERE conversationId = :conversationId LIMIT 1")
    suspend fun getConversation(conversationId: String): ConversationEntity?

    // REPLACE deletes the parent first, cascading to messages and their tool history.
    @Upsert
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

    @Query("SELECT messageId, conversationId, messageStatus, provenanceVersion, egressGrantKeysCsv, " +
        "usedOneTimeEgress, memoryProvenanceCsv FROM chat_messages WHERE role = 'assistant' AND redactedByRevocation = 0")
    suspend fun listNonRedactedAssistantMessages(): List<MessageProvenance>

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
            "WHERE conversationId = :conversationId AND messageId = :messageId AND messageStatus = 'STREAMING' AND redactedByRevocation = 0"
    )
    suspend fun finalizeStreamingMessage(conversationId: String, messageId: String, newStatus: String, encryptedContent: String): Int

    @Query("UPDATE chat_messages SET messageStatus = 'INTERRUPTED' WHERE messageStatus = 'STREAMING'")
    suspend fun markInterruptedStreamingMessages(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDeletedTombstone(tombstone: DeletedConversationEntity)

    @Query("SELECT COUNT(*) FROM deleted_conversations WHERE conversationId = :conversationId")
    suspend fun isConversationDeleted(conversationId: String): Int

    @Query("INSERT OR REPLACE INTO deleted_conversations (conversationId, deletedAtEpochMs) SELECT conversationId, :now FROM conversations")
    suspend fun markAllConversationsDeleted(now: Long)

    @Query("DELETE FROM tool_execution_summaries WHERE messageId = :messageId AND conversationId = :conversationId")
    suspend fun deleteToolSummaries(conversationId: String, messageId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertToolSummaries(summaries: List<ToolExecutionSummaryEntity>)

    @Query("SELECT * FROM tool_execution_summaries WHERE conversationId = :conversationId ORDER BY id ASC")
    suspend fun getToolSummariesForConversation(conversationId: String): List<ToolExecutionSummaryEntity>

    // Phase 3.9 Encrypted Autonomous Task Checkpoints
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCheckpoint(checkpoint: AutonomousCheckpointEntity)

    @Query("SELECT * FROM autonomous_task_checkpoints WHERE taskId = :taskId LIMIT 1")
    suspend fun getCheckpointById(taskId: String): AutonomousCheckpointEntity?

    @Query("SELECT * FROM autonomous_task_checkpoints WHERE isResumable = 1 AND redactedByRevocation = 0 AND checkpointSchemaVersion >= 2 ORDER BY updatedAtEpochMs DESC LIMIT 1")
    suspend fun getLatestResumableCheckpoint(): AutonomousCheckpointEntity?

    @Query("SELECT taskId, conversationId, checkpointSchemaVersion, egressGrantKeysCsv, usedOneTimeEgress, " +
        "memoryProvenanceCsv, usedOneTimeMemory FROM autonomous_task_checkpoints WHERE redactedByRevocation = 0 ORDER BY updatedAtEpochMs DESC")
    suspend fun listNonRedactedCheckpoints(): List<CheckpointProvenance>

    @Query("UPDATE autonomous_task_checkpoints SET status = 'INTERRUPTED' WHERE status = 'IN_PROGRESS' AND redactedByRevocation = 0")
    suspend fun markInProgressCheckpointsInterrupted(): Int

    @Query("UPDATE autonomous_task_checkpoints SET encryptedPayload = :emptyEncrypted, status = 'REDACTED', isResumable = 0, redactedByRevocation = 1 WHERE taskId = :taskId")
    suspend fun redactCheckpoint(taskId: String, emptyEncrypted: String)

    @Query("DELETE FROM autonomous_task_checkpoints WHERE taskId = :taskId")
    suspend fun deleteCheckpoint(taskId: String)

    @Query("DELETE FROM autonomous_task_checkpoints WHERE conversationId = :conversationId")
    suspend fun deleteCheckpointsForConversation(conversationId: String)

    @Query("DELETE FROM autonomous_task_checkpoints")
    suspend fun deleteAllCheckpoints()

    // Phase 3.9.1 P1-04: Deleted checkpoint tombstones
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDeletedCheckpoint(tombstone: DeletedCheckpointEntity)

    @Query("SELECT COUNT(*) FROM deleted_checkpoints WHERE taskId = :taskId")
    suspend fun isCheckpointDeleted(taskId: String): Int

    // Phase 3.9.1 P1-01: Encrypted operation-level durable write ledger
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertOperationRecord(record: AutonomousOperationEntity)

    @Query("SELECT * FROM autonomous_operation_records WHERE opKey = :opKey LIMIT 1")
    suspend fun getOperationRecord(opKey: String): AutonomousOperationEntity?

    @Query("SELECT * FROM autonomous_operation_records WHERE idempotencyKey = :idempotencyKey LIMIT 1")
    suspend fun getOperationRecordByIdempotencyKey(idempotencyKey: String): AutonomousOperationEntity?

    @Query("SELECT * FROM autonomous_operation_records WHERE taskId = :taskId ORDER BY operationSequence ASC")
    suspend fun listOperationRecordsForTask(taskId: String): List<AutonomousOperationEntity>

}
