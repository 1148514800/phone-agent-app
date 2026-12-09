package com.paos.phoneagent.memory

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Encrypted Room entity for Long-Term Memory entries stored in `paos_memory.db`
 * (Phase 3.6 Sections 5 & 6).
 *
 * Security invariants:
 * - `subject`, `content`, `tags`, and `sourceReference` are ALWAYS encrypted with
 *   AndroidKeyStore AES-256-GCM using distinct per-record & per-field AADs:
 *   `mem:<memoryId>:subject|content|tags|source`.
 * - ZERO plaintext full-text index on disk.
 * - Only non-sensitive operational metadata (`category`, `status`, `revision`, timestamps,
 *   `dataClassification`) is stored unencrypted for filtering & lifecycle management.
 */
@Entity(
    tableName = "memory_entries",
    indices = [
        Index(value = ["status", "updatedAtEpochMs"]),
        Index(value = ["category", "status"])
    ]
)
data class MemoryEntryEntity(
    @PrimaryKey
    val memoryId: String,
    val category: String,
    val encryptedSubject: String,
    val encryptedContent: String,
    val encryptedTags: String,
    val sourceType: String,
    val encryptedSourceReference: String,
    val dataClassification: String,
    val status: String,
    val revision: Int,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val lastUsedAtEpochMs: Long? = null,
    val expiresAtEpochMs: Long? = null
)

/**
 * Independent memory cloud & background-task authorization grants (Phase 3.6 Section 11).
 * Bound to exact `memoryId`, `memoryRevision`, `providerFingerprint`, and (for background tasks)
 * `taskId` + `taskRevision`.
 */
@Entity(
    tableName = "memory_grants",
    foreignKeys = [
        ForeignKey(
            entity = MemoryEntryEntity::class,
            parentColumns = ["memoryId"],
            childColumns = ["memoryId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["memoryId", "scope"]),
        Index(value = ["taskId", "taskRevision"])
    ]
)
data class MemoryGrantEntity(
    @PrimaryKey
    val grantId: String,
    val memoryId: String,
    val memoryRevision: Int,
    val scope: String, // FOREGROUND_CLOUD / BACKGROUND_TASK
    val providerFingerprint: String,
    val taskId: String? = null,
    val taskRevision: Int? = null,
    val oneTimeOnly: Boolean = false,
    val enabled: Boolean = true,
    val createdAtEpochMs: Long
)

/**
 * Tombstone table preventing late async writes from recreating a permanently deleted memory
 * (Phase 3.6 Section 5 & 11.4).
 */
@Entity(tableName = "deleted_memories")
data class DeletedMemoryTombstoneEntity(
    @PrimaryKey
    val memoryId: String,
    val deletedAtEpochMs: Long
)
