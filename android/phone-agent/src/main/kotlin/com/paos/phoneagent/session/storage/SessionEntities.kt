package com.paos.phoneagent.session.storage

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "conversations",
    indices = [Index(value = ["updatedAtEpochMs"])]
)
data class ConversationEntity(
    @PrimaryKey
    val conversationId: String,
    /** AES-256-GCM encrypted conversation title (AAD = "conv:<conversationId>:title"). */
    val encryptedTitle: String,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val providerFingerprint: String? = null
)

@Entity(
    tableName = "chat_messages",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["conversationId"],
            childColumns = ["conversationId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["conversationId", "createdAtEpochMs"])]
)
data class ChatMessageEntity(
    @PrimaryKey
    val messageId: String,
    val conversationId: String,
    val role: String, // "user" or "assistant"
    /** AES-256-GCM encrypted message body (AAD = "msg:<conversationId>:<messageId>"). Never plaintext! */
    val encryptedContent: String,
    val createdAtEpochMs: Long,
    val messageStatus: String, // COMPLETED, STREAMING, CANCELLED, FAILED, INTERRUPTED
    val hasUncertainWrite: Boolean = false,
    val noticeCode: String? = null
)

/**
 * Privacy-safe tool execution metadata summary linked to a persisted assistant message.
 * NEVER stores API keys, full private tool arguments, raw tool outputs, or hidden reasoning.
 */
@Entity(
    tableName = "tool_execution_summaries",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["conversationId"],
            childColumns = ["conversationId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["conversationId"]),
        Index(value = ["messageId"])
    ]
)
data class ToolExecutionSummaryEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val conversationId: String,
    val messageId: String,
    val runId: String,
    val toolCallId: String,
    val appId: String,
    val appName: String,
    val toolName: String,
    val sideEffect: String,
    val status: String,
    val durationMs: Long,
    val outcomeUncertain: Boolean = false,
    val cloudEgressBlocked: Boolean = false,
    val deviceName: String = "Android",
    val createdAtEpochMs: Long
)
