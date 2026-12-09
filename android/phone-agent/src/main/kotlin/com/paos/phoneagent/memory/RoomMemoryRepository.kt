package com.paos.phoneagent.memory

import android.content.Context
import androidx.room.withTransaction
import com.paos.memory.MemoryCategory
import com.paos.memory.MemoryEntry
import com.paos.memory.MemoryGrant
import com.paos.memory.MemoryGrantScope
import com.paos.memory.MemoryRepository
import com.paos.memory.MemorySourceType
import com.paos.memory.MemoryStatus
import com.paos.phoneagent.session.storage.ChatContentCipher
import com.paos.protocol.DataClassification
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

class MemoryCryptoException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Persists global Long-Term Memory enablement switch independently of chat sessions and tasks.
 */
class MemorySettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _memoryEnabled = MutableStateFlow(prefs.getBoolean(KEY_MEMORY_ENABLED, true))
    val memoryEnabled: StateFlow<Boolean> = _memoryEnabled.asStateFlow()

    fun setMemoryEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_MEMORY_ENABLED, enabled).commit()
        _memoryEnabled.value = enabled
    }

    companion object {
        private const val PREFS_NAME = "paos_memory_settings"
        private const val KEY_MEMORY_ENABLED = "memory_enabled"
    }
}

/**
 * AndroidKeyStore AES-256-GCM encrypted Room implementation of [MemoryRepository] backed by
 * `paos_memory.db` (Phase 3.6 Sections 5 & 6).
 *
 * Security invariants:
 * - Encrypts `subject`, `content`, `tags`, and `sourceReference` using distinct per-record & per-field AADs:
 *   `mem:<memoryId>:subject|content|tags|source`.
 * - NEVER falls back to plaintext on encryption or decryption failure; throws [MemoryCryptoException].
 * - Tombstone table (`deleted_memories`) prevents late async writes from recreating deleted entries.
 */
class RoomMemoryRepository(
    private val database: MemoryDatabase,
    private val cipher: ChatContentCipher
) : MemoryRepository {

    private val dao = database.memoryDao()
    private val json = Json { ignoreUnknownKeys = true }

    private val _lastCryptoError = MutableStateFlow<String?>(null)
    val lastCryptoError: StateFlow<String?> = _lastCryptoError.asStateFlow()

    fun clearCryptoError() {
        _lastCryptoError.value = null
    }

    fun observeAllEntries(): Flow<List<MemoryEntry>> =
        dao.observeAllEntries().map { rows ->
            rows.mapNotNull { row ->
                runCatching { row.toDomainStrict() }
                    .onFailure { err -> _lastCryptoError.value = err.message }
                    .getOrNull()
            }
        }

    fun observeAllGrants(): Flow<List<MemoryGrant>> =
        dao.observeAllGrants().map { rows -> rows.map { it.toDomain() } }

    override suspend fun listAll(): List<MemoryEntry> =
        dao.listAllEntries().map { it.toDomainStrict() }

    override suspend fun listActive(nowEpochMs: Long): List<MemoryEntry> =
        dao.listActiveEntries().map { it.toDomainStrict() }.filter { it.isActiveAt(nowEpochMs) }

    override suspend fun getById(memoryId: String): MemoryEntry? =
        dao.getEntry(memoryId)?.toDomainStrict()

    override suspend fun saveNew(entry: MemoryEntry): Boolean {
        val entity = entry.toEntityStrict()
        return database.withTransaction {
            if (dao.isDeletedTombstone(entry.memoryId) > 0) return@withTransaction false
            dao.insertEntryIgnore(entity) != -1L
        }
    }

    override suspend fun updateWithRevision(entry: MemoryEntry, expectedRevision: Int): Boolean {
        val entity = entry.toEntityStrict()
        return database.withTransaction {
            if (dao.isDeletedTombstone(entry.memoryId) > 0) return@withTransaction false
            dao.updateEntryIfRevisionMatches(
                memoryId = entity.memoryId,
                expectedRevision = expectedRevision,
                category = entity.category,
                encryptedSubject = entity.encryptedSubject,
                encryptedContent = entity.encryptedContent,
                encryptedTags = entity.encryptedTags,
                dataClassification = entity.dataClassification,
                status = entity.status,
                newRevision = entity.revision,
                updatedAtEpochMs = entity.updatedAtEpochMs,
                expiresAtEpochMs = entity.expiresAtEpochMs
            ) > 0
        }
    }

    override suspend fun setStatus(memoryId: String, status: MemoryStatus, nowEpochMs: Long): Boolean =
        database.withTransaction {
            if (dao.isDeletedTombstone(memoryId) > 0) return@withTransaction false
            dao.updateStatus(memoryId, status.name, nowEpochMs) > 0
        }

    override suspend fun deletePermanently(memoryId: String, nowEpochMs: Long): Boolean =
        database.withTransaction {
            dao.insertDeletedTombstone(DeletedMemoryTombstoneEntity(memoryId, nowEpochMs))
            dao.deleteGrantsForMemory(memoryId)
            dao.deleteEntry(memoryId) > 0
        }

    override suspend fun touchLastUsed(memoryIds: Collection<String>, nowEpochMs: Long) {
        val distinct = memoryIds.distinct()
        if (distinct.isNotEmpty()) {
            dao.touchLastUsed(distinct, nowEpochMs)
        }
    }

    override suspend fun isDeletedTombstone(memoryId: String): Boolean =
        dao.isDeletedTombstone(memoryId) > 0

    override suspend fun listAllGrants(): List<MemoryGrant> =
        dao.listAllGrants().map { it.toDomain() }

    override suspend fun listGrantsForMemory(memoryId: String): List<MemoryGrant> =
        dao.listGrantsForMemory(memoryId).map { it.toDomain() }

    override suspend fun listGrantsForTask(taskId: String, taskRevision: Int): List<MemoryGrant> =
        dao.listActiveGrantsForTask(taskId, taskRevision).map { it.toDomain() }

    override suspend fun upsertGrant(grant: MemoryGrant): Boolean = database.withTransaction {
        if (dao.isDeletedTombstone(grant.memoryId) > 0) return@withTransaction false
        if (dao.getEntry(grant.memoryId) == null) return@withTransaction false
        dao.upsertGrant(grant.toEntity())
        true
    }

    override suspend fun revokeGrantById(grantId: String) {
        dao.deleteGrantById(grantId)
    }

    override suspend fun revokeGrantsForMemory(memoryId: String) {
        dao.deleteGrantsForMemory(memoryId)
    }

    override suspend fun revokeStaleGrantsForMemoryRevision(memoryId: String, currentRevision: Int) {
        dao.deleteStaleGrantsForMemoryRevision(memoryId, currentRevision)
    }

    override suspend fun revokeGrantsForTask(taskId: String) {
        dao.deleteGrantsForTask(taskId)
    }

    private fun encryptStrict(plaintext: String, aad: String): String = try {
        val out = cipher.encrypt(plaintext, aad)
        if (out.isBlank()) throw MemoryCryptoException("MEMORY_ENCRYPT_FAILED: Empty ciphertext for $aad")
        out
    } catch (e: MemoryCryptoException) {
        _lastCryptoError.value = e.message
        throw e
    } catch (e: Throwable) {
        val err = MemoryCryptoException("MEMORY_ENCRYPT_FAILED: ${e.message}", e)
        _lastCryptoError.value = err.message
        throw err
    }

    private fun decryptStrict(ciphertext: String, aad: String): String {
        val plain = cipher.decrypt(ciphertext, aad)
        if (plain == null) {
            val err = MemoryCryptoException("MEMORY_DECRYPT_FAILED: Authenticated decryption failed for $aad (no plaintext fallback).")
            _lastCryptoError.value = err.message
            throw err
        }
        return plain
    }

    private fun MemoryEntry.toEntityStrict(): MemoryEntryEntity {
        val tagsJson = json.encodeToString(ListSerializer(String.serializer()), tags)
        return MemoryEntryEntity(
            memoryId = memoryId,
            category = category.name,
            encryptedSubject = encryptStrict(subject, subjectAad(memoryId)),
            encryptedContent = encryptStrict(content, contentAad(memoryId)),
            encryptedTags = encryptStrict(tagsJson, tagsAad(memoryId)),
            sourceType = sourceType.name,
            encryptedSourceReference = encryptStrict(sourceReference, sourceAad(memoryId)),
            dataClassification = dataClassification.name,
            status = status.name,
            revision = revision,
            createdAtEpochMs = createdAtEpochMs,
            updatedAtEpochMs = updatedAtEpochMs,
            lastUsedAtEpochMs = lastUsedAtEpochMs,
            expiresAtEpochMs = expiresAtEpochMs
        )
    }

    private fun MemoryEntryEntity.toDomainStrict(): MemoryEntry {
        val decSubject = decryptStrict(encryptedSubject, subjectAad(memoryId))
        val decContent = decryptStrict(encryptedContent, contentAad(memoryId))
        val decTagsJson = decryptStrict(encryptedTags, tagsAad(memoryId))
        val decSource = decryptStrict(encryptedSourceReference, sourceAad(memoryId))
        val parsedTags = runCatching {
            json.decodeFromString(ListSerializer(String.serializer()), decTagsJson)
        }.getOrElse { err ->
            throw MemoryCryptoException("MEMORY_DECODE_TAGS_FAILED: ${err.message}", err)
        }
        return MemoryEntry(
            memoryId = memoryId,
            category = runCatching { MemoryCategory.valueOf(category) }.getOrDefault(MemoryCategory.PREFERENCE),
            subject = decSubject,
            content = decContent,
            tags = parsedTags,
            sourceType = runCatching { MemorySourceType.valueOf(sourceType) }.getOrDefault(MemorySourceType.USER_MANUAL),
            sourceReference = decSource,
            dataClassification = runCatching { DataClassification.valueOf(dataClassification) }
                .getOrDefault(DataClassification.PRIVATE_CONTENT),
            status = runCatching { MemoryStatus.valueOf(status) }.getOrDefault(MemoryStatus.ACTIVE),
            revision = revision,
            createdAtEpochMs = createdAtEpochMs,
            updatedAtEpochMs = updatedAtEpochMs,
            lastUsedAtEpochMs = lastUsedAtEpochMs,
            expiresAtEpochMs = expiresAtEpochMs
        )
    }

    private fun MemoryGrant.toEntity(): MemoryGrantEntity = MemoryGrantEntity(
        grantId = grantId,
        memoryId = memoryId,
        memoryRevision = memoryRevision,
        scope = scope.name,
        providerFingerprint = providerFingerprint,
        taskId = taskId,
        taskRevision = taskRevision,
        oneTimeOnly = oneTimeOnly,
        enabled = enabled,
        createdAtEpochMs = createdAtEpochMs
    )

    private fun MemoryGrantEntity.toDomain(): MemoryGrant = MemoryGrant(
        grantId = grantId,
        memoryId = memoryId,
        memoryRevision = memoryRevision,
        scope = runCatching { MemoryGrantScope.valueOf(scope) }.getOrDefault(MemoryGrantScope.FOREGROUND_CLOUD),
        providerFingerprint = providerFingerprint,
        taskId = taskId,
        taskRevision = taskRevision,
        oneTimeOnly = oneTimeOnly,
        enabled = enabled,
        createdAtEpochMs = createdAtEpochMs
    )

    companion object {
        const val MEMORY_KEY_ALIAS = "paos_memory_aes_gcm_v1"

        fun subjectAad(memoryId: String): String = "mem:$memoryId:subject"
        fun contentAad(memoryId: String): String = "mem:$memoryId:content"
        fun tagsAad(memoryId: String): String = "mem:$memoryId:tags"
        fun sourceAad(memoryId: String): String = "mem:$memoryId:source"
    }
}
