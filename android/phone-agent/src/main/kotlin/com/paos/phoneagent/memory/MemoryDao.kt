package com.paos.phoneagent.memory

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface MemoryDao {
    @Query("SELECT * FROM memory_entries ORDER BY updatedAtEpochMs DESC, memoryId ASC")
    fun observeAllEntries(): Flow<List<MemoryEntryEntity>>

    @Query("SELECT * FROM memory_entries ORDER BY updatedAtEpochMs DESC, memoryId ASC")
    suspend fun listAllEntries(): List<MemoryEntryEntity>

    @Query("SELECT * FROM memory_entries WHERE status = 'ACTIVE' ORDER BY updatedAtEpochMs DESC, memoryId ASC")
    suspend fun listActiveEntries(): List<MemoryEntryEntity>

    @Query("SELECT * FROM memory_entries WHERE memoryId = :memoryId LIMIT 1")
    suspend fun getEntry(memoryId: String): MemoryEntryEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertEntryIgnore(entry: MemoryEntryEntity): Long

    /**
     * Revision-checked in-place UPDATE (NEVER `@Insert(REPLACE)` so FK grants aren't inadvertently mangled
     * and concurrent stale writes fail safely!).
     */
    @Query(
        "UPDATE memory_entries SET category = :category, encryptedSubject = :encryptedSubject, " +
            "encryptedContent = :encryptedContent, encryptedTags = :encryptedTags, " +
            "dataClassification = :dataClassification, status = :status, revision = :newRevision, " +
            "updatedAtEpochMs = :updatedAtEpochMs, expiresAtEpochMs = :expiresAtEpochMs " +
            "WHERE memoryId = :memoryId AND revision = :expectedRevision"
    )
    suspend fun updateEntryIfRevisionMatches(
        memoryId: String,
        expectedRevision: Int,
        category: String,
        encryptedSubject: String,
        encryptedContent: String,
        encryptedTags: String,
        dataClassification: String,
        status: String,
        newRevision: Int,
        updatedAtEpochMs: Long,
        expiresAtEpochMs: Long?
    ): Int

    @Query("UPDATE memory_entries SET status = :status, updatedAtEpochMs = :updatedAtEpochMs WHERE memoryId = :memoryId")
    suspend fun updateStatus(memoryId: String, status: String, updatedAtEpochMs: Long): Int

    @Query("UPDATE memory_entries SET lastUsedAtEpochMs = :nowEpochMs WHERE memoryId IN (:memoryIds)")
    suspend fun touchLastUsed(memoryIds: List<String>, nowEpochMs: Long)

    @Query("DELETE FROM memory_entries WHERE memoryId = :memoryId")
    suspend fun deleteEntry(memoryId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDeletedTombstone(tombstone: DeletedMemoryTombstoneEntity)

    @Query("SELECT COUNT(*) FROM deleted_memories WHERE memoryId = :memoryId")
    suspend fun isDeletedTombstone(memoryId: String): Int

    @Query("SELECT * FROM memory_grants ORDER BY createdAtEpochMs DESC")
    fun observeAllGrants(): Flow<List<MemoryGrantEntity>>

    @Query("SELECT * FROM memory_grants ORDER BY createdAtEpochMs DESC")
    suspend fun listAllGrants(): List<MemoryGrantEntity>

    @Query("SELECT * FROM memory_grants WHERE memoryId = :memoryId ORDER BY createdAtEpochMs DESC")
    suspend fun listGrantsForMemory(memoryId: String): List<MemoryGrantEntity>

    @Query(
        "SELECT * FROM memory_grants WHERE scope = 'BACKGROUND_TASK' AND taskId = :taskId " +
            "AND taskRevision = :taskRevision AND enabled = 1"
    )
    suspend fun listActiveGrantsForTask(taskId: String, taskRevision: Int): List<MemoryGrantEntity>

    @Upsert
    suspend fun upsertGrant(grant: MemoryGrantEntity)

    @Query("DELETE FROM memory_grants WHERE grantId = :grantId")
    suspend fun deleteGrantById(grantId: String)

    @Query("DELETE FROM memory_grants WHERE memoryId = :memoryId")
    suspend fun deleteGrantsForMemory(memoryId: String)

    @Query("DELETE FROM memory_grants WHERE memoryId = :memoryId AND memoryRevision != :currentRevision")
    suspend fun deleteStaleGrantsForMemoryRevision(memoryId: String, currentRevision: Int)

    @Query("DELETE FROM memory_grants WHERE scope = 'BACKGROUND_TASK' AND taskId = :taskId")
    suspend fun deleteGrantsForTask(taskId: String)
}
