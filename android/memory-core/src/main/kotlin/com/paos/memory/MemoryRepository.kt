package com.paos.memory

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Storage-agnostic contract for long-term memory persistence and independent memory grants
 * (Phase 3.6 Section 4). Implementations exist for Android encrypted Room (`paos_memory.db`)
 * and in-memory / future Desktop adapters.
 */
interface MemoryRepository {
    suspend fun listAll(): List<MemoryEntry>
    suspend fun listActive(nowEpochMs: Long = System.currentTimeMillis()): List<MemoryEntry>
    suspend fun getById(memoryId: String): MemoryEntry?
    suspend fun saveNew(entry: MemoryEntry): Boolean
    suspend fun updateWithRevision(entry: MemoryEntry, expectedRevision: Int): Boolean
    suspend fun setStatus(memoryId: String, status: MemoryStatus, nowEpochMs: Long = System.currentTimeMillis()): Boolean
    suspend fun deletePermanently(memoryId: String, nowEpochMs: Long = System.currentTimeMillis()): Boolean
    suspend fun touchLastUsed(memoryIds: Collection<String>, nowEpochMs: Long = System.currentTimeMillis())
    suspend fun isDeletedTombstone(memoryId: String): Boolean

    suspend fun listAllGrants(): List<MemoryGrant>
    suspend fun listGrantsForMemory(memoryId: String): List<MemoryGrant>
    suspend fun listGrantsForTask(taskId: String, taskRevision: Int): List<MemoryGrant>
    suspend fun upsertGrant(grant: MemoryGrant): Boolean
    suspend fun revokeGrantById(grantId: String)
    suspend fun revokeGrantsForMemory(memoryId: String)
    suspend fun revokeStaleGrantsForMemoryRevision(memoryId: String, currentRevision: Int)
    suspend fun revokeGrantsForTask(taskId: String)
}

/**
 * Thread-safe pure-JVM implementation for unit tests and future desktop/non-Android hosts.
 */
class InMemoryMemoryRepository : MemoryRepository {
    private val lock = Mutex()
    private val entries = LinkedHashMap<String, MemoryEntry>()
    private val grants = LinkedHashMap<String, MemoryGrant>()
    private val deletedTombstones = HashSet<String>()

    override suspend fun listAll(): List<MemoryEntry> = lock.withLock {
        entries.values.sortedByDescending { it.updatedAtEpochMs }
    }

    override suspend fun listActive(nowEpochMs: Long): List<MemoryEntry> = lock.withLock {
        entries.values.filter { it.isActiveAt(nowEpochMs) }.sortedByDescending { it.updatedAtEpochMs }
    }

    override suspend fun getById(memoryId: String): MemoryEntry? = lock.withLock {
        entries[memoryId]
    }

    override suspend fun saveNew(entry: MemoryEntry): Boolean = lock.withLock {
        if (entry.memoryId in deletedTombstones || entry.memoryId in entries) return@withLock false
        entries[entry.memoryId] = entry
        true
    }

    override suspend fun updateWithRevision(entry: MemoryEntry, expectedRevision: Int): Boolean = lock.withLock {
        if (entry.memoryId in deletedTombstones) return@withLock false
        val current = entries[entry.memoryId] ?: return@withLock false
        if (current.revision != expectedRevision) return@withLock false
        entries[entry.memoryId] = entry
        true
    }

    override suspend fun setStatus(memoryId: String, status: MemoryStatus, nowEpochMs: Long): Boolean = lock.withLock {
        val current = entries[memoryId] ?: return@withLock false
        entries[memoryId] = current.copy(status = status, updatedAtEpochMs = nowEpochMs)
        true
    }

    override suspend fun deletePermanently(memoryId: String, nowEpochMs: Long): Boolean = lock.withLock {
        deletedTombstones.add(memoryId)
        val existed = entries.remove(memoryId) != null
        grants.entries.removeIf { it.value.memoryId == memoryId }
        existed
    }

    override suspend fun touchLastUsed(memoryIds: Collection<String>, nowEpochMs: Long) = lock.withLock {
        for (id in memoryIds) {
            val cur = entries[id] ?: continue
            entries[id] = cur.copy(lastUsedAtEpochMs = nowEpochMs)
        }
    }

    override suspend fun isDeletedTombstone(memoryId: String): Boolean = lock.withLock {
        memoryId in deletedTombstones
    }

    override suspend fun listAllGrants(): List<MemoryGrant> = lock.withLock {
        grants.values.toList()
    }

    override suspend fun listGrantsForMemory(memoryId: String): List<MemoryGrant> = lock.withLock {
        grants.values.filter { it.memoryId == memoryId }
    }

    override suspend fun listGrantsForTask(taskId: String, taskRevision: Int): List<MemoryGrant> = lock.withLock {
        grants.values.filter {
            it.scope == MemoryGrantScope.BACKGROUND_TASK &&
                it.taskId == taskId &&
                it.taskRevision == taskRevision &&
                it.enabled
        }
    }

    override suspend fun upsertGrant(grant: MemoryGrant): Boolean = lock.withLock {
        if (grant.memoryId in deletedTombstones || grant.memoryId !in entries) return@withLock false
        grants[grant.grantId] = grant
        true
    }

    override suspend fun revokeGrantById(grantId: String) = lock.withLock {
        grants.remove(grantId)
        Unit
    }

    override suspend fun revokeGrantsForMemory(memoryId: String) = lock.withLock {
        grants.entries.removeIf { it.value.memoryId == memoryId }
        Unit
    }

    override suspend fun revokeStaleGrantsForMemoryRevision(memoryId: String, currentRevision: Int) = lock.withLock {
        grants.entries.removeIf { it.value.memoryId == memoryId && it.value.memoryRevision != currentRevision }
        Unit
    }

    override suspend fun revokeGrantsForTask(taskId: String) = lock.withLock {
        grants.entries.removeIf { it.value.scope == MemoryGrantScope.BACKGROUND_TASK && it.value.taskId == taskId }
        Unit
    }
}
