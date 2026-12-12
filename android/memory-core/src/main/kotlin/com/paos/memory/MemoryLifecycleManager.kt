package com.paos.memory

import com.paos.protocol.DataClassification
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.UUID

/**
 * Coordinates validated Long-Term Memory CRUD, conflict resolution, revision-checked updates,
 * grant invalidation on edits/deletes, and mutation event broadcasting for provenance cleanup
 * (Phase 3.6 Sections 4, 5, 6, 8 & 11).
 */
class MemoryLifecycleManager(
    val repository: MemoryRepository,
    val retriever: MemoryRetriever = DeterministicLocalMemoryRetriever(),
    val policy: MemoryPolicy = MemoryPolicy(),
    val contextBuilder: MemoryContextBuilder = MemoryContextBuilder()
) {
    private val _mutations = MutableSharedFlow<MemoryMutationEvent>(extraBufferCapacity = 32)
    val mutations: SharedFlow<MemoryMutationEvent> = _mutations.asSharedFlow()

    suspend fun createMemory(
        category: MemoryCategory,
        subject: String,
        content: String,
        tags: List<String> = emptyList(),
        sourceType: MemorySourceType = MemorySourceType.USER_MANUAL,
        sourceReference: String = "",
        dataClassification: DataClassification = DataClassification.PRIVATE_CONTENT,
        expiresAtEpochMs: Long? = null,
        nowEpochMs: Long = System.currentTimeMillis()
    ): Result<MemoryEntry> = runCatching {
        val cleanSubject = subject.trim()
        val cleanContent = content.trim()
        val cleanTags = tags.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(10)

        require(cleanSubject.isNotEmpty() && cleanSubject.length <= MAX_SUBJECT_CHARS) {
            "MEMORY_INVALID_SUBJECT: Subject must be 1..$MAX_SUBJECT_CHARS characters."
        }
        require(cleanContent.isNotEmpty() && cleanContent.length <= MAX_CONTENT_CHARS) {
            "MEMORY_INVALID_CONTENT: Content must be 1..$MAX_CONTENT_CHARS characters."
        }
        val secretCheck = MemorySecretGuard.check(cleanSubject, cleanContent, cleanTags)
        require(secretCheck.allowed) {
            "MEMORY_SECRET_REJECTED:${secretCheck.reasonCode}: Credentials, API keys, OTPs, and passwords cannot be saved to long-term memory."
        }

        val entry = MemoryEntry(
            memoryId = "mem-${UUID.randomUUID().toString().take(12)}",
            category = category,
            subject = cleanSubject,
            content = cleanContent,
            tags = cleanTags,
            sourceType = sourceType,
            sourceReference = sourceReference.trim().take(120),
            dataClassification = dataClassification,
            status = MemoryStatus.ACTIVE,
            revision = 1,
            createdAtEpochMs = nowEpochMs,
            updatedAtEpochMs = nowEpochMs,
            lastUsedAtEpochMs = null,
            expiresAtEpochMs = expiresAtEpochMs
        )
        check(repository.saveNew(entry)) { "MEMORY_SAVE_CONFLICT" }
        _mutations.tryEmit(
            MemoryMutationEvent(
                memoryId = entry.memoryId,
                previousRevision = null,
                newRevision = entry.revision,
                kind = MemoryMutationKind.CREATED
            )
        )
        entry
    }

    /**
     * Revision-checked update (Phase 3.6 Section 8):
     * - Prevents concurrent overwrites via `expectedRevision`.
     * - Increments `revision` AND revokes all previous-revision cloud & background task grants!
     */
    suspend fun updateMemory(
        memoryId: String,
        expectedRevision: Int,
        category: MemoryCategory,
        subject: String,
        content: String,
        tags: List<String>,
        dataClassification: DataClassification? = null,
        expiresAtEpochMs: Long? = null,
        nowEpochMs: Long = System.currentTimeMillis()
    ): Result<MemoryEntry> = runCatching {
        val existing = requireNotNull(repository.getById(memoryId)) { "MEMORY_NOT_FOUND" }
        require(existing.revision == expectedRevision) {
            "MEMORY_REVISION_CONFLICT: Expected revision $expectedRevision, found ${existing.revision}."
        }
        val cleanSubject = subject.trim()
        val cleanContent = content.trim()
        val cleanTags = tags.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(10)

        require(cleanSubject.isNotEmpty() && cleanSubject.length <= MAX_SUBJECT_CHARS) {
            "MEMORY_INVALID_SUBJECT"
        }
        require(cleanContent.isNotEmpty() && cleanContent.length <= MAX_CONTENT_CHARS) {
            "MEMORY_INVALID_CONTENT"
        }
        val secretCheck = MemorySecretGuard.check(cleanSubject, cleanContent, cleanTags)
        require(secretCheck.allowed) {
            "MEMORY_SECRET_REJECTED:${secretCheck.reasonCode}"
        }

        val updated = existing.copy(
            category = category,
            subject = cleanSubject,
            content = cleanContent,
            tags = cleanTags,
            dataClassification = dataClassification ?: existing.dataClassification,
            revision = existing.revision + 1,
            updatedAtEpochMs = nowEpochMs,
            expiresAtEpochMs = expiresAtEpochMs
        )
        check(repository.updateWithRevision(updated, expectedRevision)) {
            "MEMORY_REVISION_CONFLICT"
        }
        // Invalidate ALL old-revision cloud and background grants immediately!
        repository.revokeStaleGrantsForMemoryRevision(memoryId, updated.revision)
        _mutations.tryEmit(
            MemoryMutationEvent(
                memoryId = memoryId,
                previousRevision = expectedRevision,
                newRevision = updated.revision,
                kind = MemoryMutationKind.UPDATED
            )
        )
        updated
    }

    /**
     * Resolves a user-confirmed candidate against an optional conflicting existing memory
     * (Phase 3.6 Section 8).
     */
    suspend fun confirmCandidate(
        candidate: MemoryCandidate,
        resolution: MemoryConflictResolution,
        conflictingMemory: MemoryEntry? = null,
        nowEpochMs: Long = System.currentTimeMillis()
    ): Result<MemoryEntry?> = runCatching {
        when (resolution) {
            MemoryConflictResolution.KEEP_EXISTING -> conflictingMemory
            MemoryConflictResolution.UPDATE_EXISTING -> {
                val target = requireNotNull(conflictingMemory) { "CONFLICT_TARGET_REQUIRED" }
                updateMemory(
                    memoryId = target.memoryId,
                    expectedRevision = target.revision,
                    category = candidate.category,
                    subject = candidate.subject,
                    content = candidate.content,
                    tags = candidate.tags,
                    dataClassification = candidate.dataClassification,
                    expiresAtEpochMs = target.expiresAtEpochMs,
                    nowEpochMs = nowEpochMs
                ).getOrThrow()
            }
            MemoryConflictResolution.DISABLE_OLD_AND_CREATE_NEW -> {
                val target = requireNotNull(conflictingMemory) { "CONFLICT_TARGET_REQUIRED" }
                setMemoryStatus(target.memoryId, MemoryStatus.SUPERSEDED, nowEpochMs).getOrThrow()
                createMemory(
                    category = candidate.category,
                    subject = candidate.subject,
                    content = candidate.content,
                    tags = candidate.tags,
                    sourceType = candidate.sourceType,
                    sourceReference = candidate.sourceReference,
                    dataClassification = candidate.dataClassification,
                    nowEpochMs = nowEpochMs
                ).getOrThrow()
            }
            MemoryConflictResolution.CREATE_NEW -> {
                createMemory(
                    category = candidate.category,
                    subject = candidate.subject,
                    content = candidate.content,
                    tags = candidate.tags,
                    sourceType = candidate.sourceType,
                    sourceReference = candidate.sourceReference,
                    dataClassification = candidate.dataClassification,
                    nowEpochMs = nowEpochMs
                ).getOrThrow()
            }
        }
    }

    suspend fun setMemoryStatus(
        memoryId: String,
        status: MemoryStatus,
        nowEpochMs: Long = System.currentTimeMillis()
    ): Result<MemoryEntry> = runCatching {
        val existing = requireNotNull(repository.getById(memoryId)) { "MEMORY_NOT_FOUND" }
        check(repository.setStatus(memoryId, status, nowEpochMs)) { "MEMORY_STATUS_UPDATE_FAILED" }
        if (status != MemoryStatus.ACTIVE) {
            repository.revokeGrantsForMemory(memoryId)
        }
        val updated = requireNotNull(repository.getById(memoryId))
        _mutations.tryEmit(
            MemoryMutationEvent(
                memoryId = memoryId,
                previousRevision = existing.revision,
                newRevision = updated.revision,
                kind = if (status == MemoryStatus.ACTIVE) MemoryMutationKind.ENABLED else MemoryMutationKind.DISABLED
            )
        )
        updated
    }

    /**
     * Permanently deletes a memory entry, inserts a tombstone blocking late writes, revokes all grants,
     * and emits a [MemoryMutationKind.DELETED] event for provenance cleanup (Phase 3.6 Section 5 & 11.4).
     */
    suspend fun deleteMemory(
        memoryId: String,
        nowEpochMs: Long = System.currentTimeMillis()
    ): Boolean {
        val existing = repository.getById(memoryId)
        val removed = repository.deletePermanently(memoryId, nowEpochMs)
        _mutations.tryEmit(
            MemoryMutationEvent(
                memoryId = memoryId,
                previousRevision = existing?.revision,
                newRevision = null,
                kind = MemoryMutationKind.DELETED
            )
        )
        return removed
    }

    suspend fun grantForegroundCloudAccess(
        memoryId: String,
        providerFingerprint: String,
        oneTimeOnly: Boolean = false,
        expectedRevision: Int? = null,
        nowEpochMs: Long = System.currentTimeMillis()
    ): Result<MemoryGrant> = runCatching {
        val entry = requireNotNull(repository.getById(memoryId)) { "MEMORY_NOT_FOUND" }
        require(entry.isActiveAt(nowEpochMs)) { "MEMORY_NOT_ACTIVE" }
        if (expectedRevision != null) {
            require(entry.revision == expectedRevision) {
                "MEMORY_REVISION_CHANGED_DURING_CONFIRMATION: expected=$expectedRevision actual=${entry.revision}"
            }
        }
        require(entry.dataClassification != DataClassification.SENSITIVE) { "SENSITIVE_MEMORY_CLOUD_PROHIBITED" }
        require(MemorySecretGuard.checkEntry(entry).allowed) { "MEMORY_SECRET_REJECTED" }
        require(providerFingerprint.isNotBlank()) { "PROVIDER_FINGERPRINT_REQUIRED" }

        val grant = MemoryGrant(
            grantId = MemoryPolicy.foregroundGrantId(entry.memoryId, providerFingerprint),
            memoryId = entry.memoryId,
            memoryRevision = entry.revision,
            scope = MemoryGrantScope.FOREGROUND_CLOUD,
            providerFingerprint = providerFingerprint,
            oneTimeOnly = oneTimeOnly,
            enabled = true,
            createdAtEpochMs = nowEpochMs
        )
        check(repository.upsertGrant(grant)) { "MEMORY_GRANT_SAVE_FAILED" }
        grant
    }

    suspend fun setBackgroundTaskMemoryGrants(
        taskId: String,
        taskRevision: Int,
        memoryIds: Collection<String>,
        providerFingerprint: String,
        nowEpochMs: Long = System.currentTimeMillis()
    ): Result<List<MemoryGrant>> = runCatching {
        repository.revokeGrantsForTask(taskId)
        if (memoryIds.isEmpty()) return@runCatching emptyList()
        require(providerFingerprint.isNotBlank()) { "PROVIDER_FINGERPRINT_REQUIRED" }

        val saved = mutableListOf<MemoryGrant>()
        for (memId in memoryIds.distinct().take(MemoryRetriever.HARD_MAX_RESULTS)) {
            val entry = repository.getById(memId) ?: continue
            if (!entry.isActiveAt(nowEpochMs)) continue
            if (entry.dataClassification == DataClassification.SENSITIVE) continue
            if (!MemorySecretGuard.checkEntry(entry).allowed) continue

            val grant = MemoryGrant(
                grantId = MemoryPolicy.backgroundGrantId(taskId, taskRevision, entry.memoryId, providerFingerprint),
                memoryId = entry.memoryId,
                memoryRevision = entry.revision,
                scope = MemoryGrantScope.BACKGROUND_TASK,
                providerFingerprint = providerFingerprint,
                taskId = taskId,
                taskRevision = taskRevision,
                oneTimeOnly = false,
                enabled = true,
                createdAtEpochMs = nowEpochMs
            )
            if (repository.upsertGrant(grant)) {
                saved.add(grant)
            }
        }
        saved
    }

    suspend fun revokeForegroundGrant(memoryId: String, providerFingerprint: String) {
        val existing = repository.getById(memoryId)
        repository.revokeGrantById(MemoryPolicy.foregroundGrantId(memoryId, providerFingerprint))
        _mutations.tryEmit(
            MemoryMutationEvent(
                memoryId = memoryId,
                previousRevision = existing?.revision,
                newRevision = existing?.revision,
                kind = MemoryMutationKind.GRANT_REVOKED,
                foregroundOnly = true
            )
        )
    }

    suspend fun revokeAllGrantsForMemory(memoryId: String) {
        val existing = repository.getById(memoryId)
        repository.revokeGrantsForMemory(memoryId)
        _mutations.tryEmit(
            MemoryMutationEvent(
                memoryId = memoryId,
                previousRevision = existing?.revision,
                newRevision = existing?.revision,
                kind = MemoryMutationKind.GRANT_REVOKED
            )
        )
    }

    companion object {
        const val MAX_SUBJECT_CHARS = 80
        const val MAX_CONTENT_CHARS = 600
    }
}
