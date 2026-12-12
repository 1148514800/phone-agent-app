package com.paos.memory

import com.paos.protocol.DataClassification
import kotlinx.serialization.Serializable

/**
 * Long-term memory categories (Phase 3.6 Section 5).
 * Strictly distinct from chat history, short-term Agent context, and business APP data.
 */
@Serializable
enum class MemoryCategory {
    PREFERENCE,
    HABIT,
    GOAL,
    PROJECT,
    KNOWLEDGE,
    INTERACTION
}

@Serializable
enum class MemoryStatus {
    ACTIVE,
    DISABLED,
    SUPERSEDED,
    EXPIRED
}

@Serializable
enum class MemorySourceType {
    USER_MANUAL,
    USER_CONFIRMED,
    APP_DERIVED
}

@Serializable
enum class MemoryGrantScope {
    FOREGROUND_CLOUD,
    BACKGROUND_TASK
}

@Serializable
enum class MemoryConflictResolution {
    UPDATE_EXISTING,
    KEEP_EXISTING,
    CREATE_NEW,
    DISABLE_OLD_AND_CREATE_NEW
}

/**
 * Core domain model for a persisted long-term memory entry (Phase 3.6 Section 5).
 */
@Serializable
data class MemoryEntry(
    val memoryId: String,
    val category: MemoryCategory,
    val subject: String,
    val content: String,
    val tags: List<String> = emptyList(),
    val sourceType: MemorySourceType,
    val sourceReference: String = "",
    val dataClassification: DataClassification = DataClassification.PRIVATE_CONTENT,
    val status: MemoryStatus = MemoryStatus.ACTIVE,
    val revision: Int = 1,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val lastUsedAtEpochMs: Long? = null,
    val expiresAtEpochMs: Long? = null
) {
    fun isExpiredAt(nowEpochMs: Long): Boolean =
        expiresAtEpochMs != null && expiresAtEpochMs <= nowEpochMs

    fun isActiveAt(nowEpochMs: Long): Boolean =
        status == MemoryStatus.ACTIVE && !isExpiredAt(nowEpochMs)

    fun provenanceToken(): String = "$memoryId:r$revision"
}

/**
 * Unsaved structured memory candidate presented to the user for explicit confirmation
 * before persistence (Phase 3.6 Section 7).
 */
@Serializable
data class MemoryCandidate(
    val candidateId: String,
    val category: MemoryCategory,
    val subject: String,
    val content: String,
    val tags: List<String> = emptyList(),
    val sourceType: MemorySourceType,
    val sourceReference: String = "",
    val dataClassification: DataClassification = DataClassification.PRIVATE_CONTENT
)

/**
 * Detected overlap or potential update conflict between a new candidate and an existing ACTIVE memory
 * (Phase 3.6 Section 8).
 */
data class MemoryConflict(
    val existingMemory: MemoryEntry,
    val reason: String,
    val similarityScore: Double
)

/**
 * Independent authorization grant binding a specific memory version (`memoryId` + `memoryRevision`)
 * to either foreground cloud usage (`providerFingerprint`) or a specific proactive background task
 * (`taskId` + `taskRevision` + `providerFingerprint`) (Phase 3.6 Section 11).
 *
 * Default policy is DENY: creating a memory NEVER implicitly grants cloud or background usage.
 */
@Serializable
data class MemoryGrant(
    val grantId: String,
    val memoryId: String,
    val memoryRevision: Int,
    val scope: MemoryGrantScope,
    val providerFingerprint: String,
    val taskId: String? = null,
    val taskRevision: Int? = null,
    val oneTimeOnly: Boolean = false,
    val enabled: Boolean = true,
    val createdAtEpochMs: Long
)

data class RetrievedMemory(
    val entry: MemoryEntry,
    val score: Double,
    val matchedTerms: Set<String>
)

data class MemoryContextPayload(
    val contextBlock: String,
    val usedMemories: List<MemoryEntry>,
    val usedGrantIds: Set<String>,
    val usedOneTimeGrant: Boolean,
    val truncated: Boolean
) {
    val provenanceTokens: Set<String>
        get() = usedMemories.map { it.provenanceToken() }.toSet()

    companion object {
        val EMPTY = MemoryContextPayload(
            contextBlock = "",
            usedMemories = emptyList(),
            usedGrantIds = emptySet(),
            usedOneTimeGrant = false,
            truncated = false
        )
    }
}

/**
 * Summary of an explicit memory lifecycle change used to trigger provenance cleanup and run cancellation.
 */
data class MemoryMutationEvent(
    val memoryId: String,
    val previousRevision: Int?,
    val newRevision: Int?,
    val kind: MemoryMutationKind,
    val foregroundOnly: Boolean = false
)

enum class MemoryMutationKind {
    CREATED,
    UPDATED,
    DISABLED,
    ENABLED,
    DELETED,
    GRANT_REVOKED
}
