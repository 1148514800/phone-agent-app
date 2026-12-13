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
    val messageStatus: String, // COMPLETED, STREAMING, CANCELLED, FAILED, INTERRUPTED, REDACTED
    val hasUncertainWrite: Boolean = false,
    val noticeCode: String? = null,
    // Phase 3.5 Section 2.2 Provenance metadata for cloud-egress revocation cleanup:
    val providerFingerprint: String? = null,
    /** Comma-separated CloudEgressGrantKey.storageKey values relied upon to produce this message. */
    val egressGrantKeysCsv: String = "",
    /** True if this assistant output relied on a one-time cloud egress consent. */
    val usedOneTimeEgress: Boolean = false,
    /** 0 = legacy Phase 3.4 row with unknown provenance (conservatively redacted on revocation); >= 1 = tracked. */
    val provenanceVersion: Int = 1,
    val redactedByRevocation: Boolean = false,
    /** Phase 3.6 Section 11.4: Comma-separated `memoryId:r<rev>` tokens relied upon to generate this message. */
    val memoryProvenanceCsv: String = ""
)

/**
 * Tombstone table preventing late async writes from recreating a deleted conversation
 * (Phase 3.5 Section 2.4).
 */
@Entity(tableName = "deleted_conversations")
data class DeletedConversationEntity(
    @PrimaryKey
    val conversationId: String,
    val deletedAtEpochMs: Long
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

/**
 * Phase 3.9 Encrypted Autonomous Task Checkpoint (stored in `paos_sessions.db` v4).
 *
 * Security invariants:
 * - `encryptedPayload` is AES-256-GCM encrypted JSON of [com.paos.agent.core.autonomous.AutonomousTaskCheckpoint]
 *   with AAD = `"cp:<taskId>"` — zero plaintext goals/plans/step summaries in SQLite!
 * - Tracks provenance (`providerFingerprint`, `egressGrantKeysCsv`, `usedOneTimeEgress`, `memoryProvenanceCsv`)
 *   so cloud egress or memory revocation redacts affected checkpoints automatically.
 * - Never stores API keys, raw private tool arguments, or full raw private tool outputs.
 */
@Entity(
    tableName = "autonomous_task_checkpoints",
    indices = [
        Index(value = ["conversationId"]),
        Index(value = ["updatedAtEpochMs"])
    ]
)
data class AutonomousCheckpointEntity(
    @PrimaryKey
    val taskId: String,
    val conversationId: String,
    val status: String, // INTERRUPTED, PARTIALLY_COMPLETED, WAITING_USER, COMPLETED, FAILED, CANCELLED, UNVERIFIED, REDACTED
    val planRevision: Int,
    val hasUncertainWrite: Boolean,
    val isResumable: Boolean,
    /** AES-256-GCM encrypted AutonomousTaskCheckpoint JSON (AAD = "cp:<taskId>"). */
    val encryptedPayload: String,
    val providerFingerprint: String? = null,
    val egressGrantKeysCsv: String = "",
    val usedOneTimeEgress: Boolean = false,
    val memoryProvenanceCsv: String = "",
    val redactedByRevocation: Boolean = false,
    val updatedAtEpochMs: Long,
    /** Phase 3.9.1 Room v5 columns (default 1 marks legacy v4 checkpoints as non-resumable). */
    val checkpointSchemaVersion: Int = 1,
    val usedOneTimeMemory: Boolean = false,
    val credentialRevision: Long = 0L
)

/**
 * Phase 3.9.1 P1-04: Tombstone table preventing late async checkpoint saves from resurrecting
 * a dismissed or deleted autonomous task checkpoint.
 */
@Entity(tableName = "deleted_checkpoints")
data class DeletedCheckpointEntity(
    @PrimaryKey
    val taskId: String,
    val deletedAtEpochMs: Long
)

/**
 * Phase 3.9.1 P1-01: Encrypted, operation-level durable write ledger (`paos_sessions.db` v5).
 *
 * Security invariants:
 * - `encryptedPayload` is AES-256-GCM encrypted JSON of [com.paos.agent.core.autonomous.AutonomousOperationRecord]
 *   with AAD = `"op:<taskId>:<logicalOperationId>"`.
 * - Never stores raw private tool arguments, note bodies, or API keys.
 * - Persisted BEFORE IPC dispatch (`PREPARED` -> `DISPATCHED`) and updated to `CONFIRMED_SUCCESS`
 *   BEFORE clearing [com.paos.agent.core.PendingWriteJournal].
 */
@Entity(
    tableName = "autonomous_operation_records",
    indices = [
        Index(value = ["taskId"]),
        Index(value = ["idempotencyKey"]),
        Index(value = ["updatedAtEpochMs"])
    ]
)
data class AutonomousOperationEntity(
    @PrimaryKey
    val opKey: String, // "$taskId|$logicalOperationId"
    val taskId: String,
    val logicalOperationId: String,
    val stepId: String,
    val operationSequence: Int,
    val targetGrantScopeKey: String,
    val aapToolName: String,
    val canonicalArgsHash: String,
    val idempotencyKey: String,
    val state: String,
    val encryptedPayload: String,
    val updatedAtEpochMs: Long
)
