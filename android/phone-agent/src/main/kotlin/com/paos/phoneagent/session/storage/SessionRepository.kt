package com.paos.phoneagent.session.storage

import androidx.room.withTransaction
import com.paos.agent.core.ToolExecutionRecord
import com.paos.agent.core.autonomous.AutonomousOperationLedger
import com.paos.agent.core.autonomous.AutonomousOperationRecord
import com.paos.agent.core.autonomous.AutonomousOperationState
import com.paos.agent.core.autonomous.AutonomousTaskCheckpoint
import com.paos.agent.core.autonomous.LedgerErrorKind
import com.paos.agent.core.autonomous.LedgerReadResult
import com.paos.protocol.AapCodec
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.time.Instant

data class ConversationSummary(
    val conversationId: String,
    val title: String,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val providerFingerprint: String?
)

data class PersistedChatMessage(
    val messageId: String,
    val conversationId: String,
    val isUser: Boolean,
    val content: String,
    val createdAtEpochMs: Long,
    val messageStatus: String,
    val hasUncertainWrite: Boolean,
    val noticeCode: String?,
    val toolRecords: List<ToolExecutionRecord>,
    val providerFingerprint: String? = null,
    val egressGrantKeys: Set<String> = emptySet(),
    val usedOneTimeEgress: Boolean = false,
    val provenanceVersion: Int = 1,
    val redactedByRevocation: Boolean = false,
    val memoryProvenanceTokens: Set<String> = emptySet()
)

data class RevocationHistoryCleanupResult(
    val redactedMessageCount: Int,
    val affectedConversationIds: Set<String>,
    val redactedMessageIds: Set<String> = emptySet()
)

/**
 * Local encrypted session history repository (Phase 3.4 Section 6).
 *
 * Security invariants:
 * - All conversation titles and chat message bodies are encrypted via AndroidKeyStore AES-256-GCM
 *   before touching SQLite (zero plaintext private bodies in `paos_sessions.db`).
 * - Never stores API keys, full tool arguments, raw tool outputs, or hidden reasoning.
 * - Deleting conversations NEVER clears the global `PendingWriteJournal`.
 * - Loaded history is strictly display-only; caller MUST NEVER feed persisted history back as
 *   trusted tool-output model context across restarts or provider switches.
 */
class SessionRepository(
    private val database: SessionDatabase,
    private val cipher: ChatContentCipher
) {
    private val dao = database.sessionDao()

    fun observeConversations(): Flow<List<ConversationSummary>> =
        dao.observeAllConversations().map { rows ->
            rows.map { row ->
                ConversationSummary(
                    conversationId = row.conversationId,
                    title = cipher.decrypt(row.encryptedTitle, titleAad(row.conversationId))
                        ?.ifBlank { DEFAULT_FALLBACK_TITLE }
                        ?: DEFAULT_FALLBACK_TITLE,
                    createdAtEpochMs = row.createdAtEpochMs,
                    updatedAtEpochMs = row.updatedAtEpochMs,
                    providerFingerprint = row.providerFingerprint
                )
            }
        }

    suspend fun markInterruptedOnStartup(): Int {
        dao.markInProgressCheckpointsInterrupted()
        return dao.markInterruptedStreamingMessages()
    }

    /**
     * Phase 3.9 & 3.9.1 P1-04: Persists an AES-256-GCM encrypted [AutonomousTaskCheckpoint] bound via AAD `"cp:<taskId>"`.
     * Refuses to write if the parent conversation or checkpoint was deleted or already redacted by revocation.
     * Fails closed (returns `false`) on any encryption or database error.
     */
    suspend fun saveAutonomousCheckpoint(
        checkpoint: AutonomousTaskCheckpoint,
        egressGrantKeys: Set<String> = emptySet(),
        usedOneTimeEgress: Boolean = false,
        memoryProvenanceTokens: Set<String> = emptySet()
    ): Boolean = runCatching {
        val mergedEgress = (egressGrantKeys + checkpoint.egressGrantKeys)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        val mergedMemory = (memoryProvenanceTokens + checkpoint.memoryProvenanceTokens)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        val mergedUsedOneTimeEgress = usedOneTimeEgress || checkpoint.usedOneTimeEgress
        val normalizedCheckpoint = checkpoint.copy(
            egressGrantKeys = mergedEgress,
            usedOneTimeEgress = mergedUsedOneTimeEgress,
            memoryProvenanceTokens = mergedMemory
        )
        val rawJson = AapCodec.json.encodeToString(AutonomousTaskCheckpoint.serializer(), normalizedCheckpoint)
        val encrypted = cipher.encrypt(rawJson, checkpointAad(checkpoint.taskId))
        val encodedEgress = mergedEgress.sorted().joinToString(PROVENANCE_DELIMITER)
        val encodedMemory = mergedMemory.sorted().joinToString(PROVENANCE_DELIMITER)
        database.withTransaction {
            if (dao.isConversationDeleted(checkpoint.conversationId) > 0) {
                return@withTransaction false
            }
            if (dao.isCheckpointDeleted(checkpoint.taskId) > 0) {
                return@withTransaction false
            }
            val existing = dao.getCheckpointById(checkpoint.taskId)
            if (existing != null && existing.redactedByRevocation) {
                return@withTransaction false
            }
            dao.upsertCheckpoint(
                AutonomousCheckpointEntity(
                    taskId = checkpoint.taskId,
                    conversationId = checkpoint.conversationId,
                    status = checkpoint.status.name,
                    planRevision = checkpoint.plan?.planRevision ?: 0,
                    hasUncertainWrite = checkpoint.hasUncertainWrite,
                    isResumable = normalizedCheckpoint.isResumable,
                    encryptedPayload = encrypted,
                    providerFingerprint = checkpoint.providerFingerprint,
                    egressGrantKeysCsv = encodedEgress,
                    usedOneTimeEgress = mergedUsedOneTimeEgress,
                    memoryProvenanceCsv = encodedMemory,
                    redactedByRevocation = false,
                    updatedAtEpochMs = checkpoint.updatedAtEpochMs,
                    checkpointSchemaVersion = checkpoint.checkpointSchemaVersion,
                    usedOneTimeMemory = checkpoint.usedOneTimeMemory,
                    credentialRevision = checkpoint.credentialRevision ?: 0L
                )
            )
            true
        }
    }.getOrDefault(false)

    suspend fun loadLatestResumableCheckpoint(): AutonomousTaskCheckpoint? {
        val entity = dao.getLatestResumableCheckpoint() ?: return null
        if (dao.isCheckpointDeleted(entity.taskId) > 0) return null
        return decryptCheckpoint(entity)?.takeIf { it.isResumable }
    }

    suspend fun loadCheckpoint(taskId: String): AutonomousTaskCheckpoint? {
        if (dao.isCheckpointDeleted(taskId) > 0) return null
        val entity = dao.getCheckpointById(taskId) ?: return null
        if (entity.redactedByRevocation) return null
        return decryptCheckpoint(entity)
    }

    suspend fun deleteCheckpoint(taskId: String) {
        val now = System.currentTimeMillis()
        database.withTransaction {
            dao.insertDeletedCheckpoint(DeletedCheckpointEntity(taskId, now))
            dao.deleteCheckpoint(taskId)
        }
    }

    /**
     * Phase 3.9.1 / 3.9.2 P1-01: Fail-closed encrypted Room-backed [AutonomousOperationLedger]
     * stored in `paos_sessions.db` v5.
     *
     * Security invariants:
     * - Never converts SQLite/IO exceptions or decryption/integrity failures into empty lists or null.
     * - Verifies row metadata (`taskId`, `logicalOperationId`, `state`, `idempotencyKey`) against the
     *   authenticated AES-256-GCM payload so corrupted/tampered rows fail closed (`DECRYPTION_OR_CORRUPTION`).
     * - Refuses any state transition that would downgrade or overwrite an already `CONFIRMED_SUCCESS` record.
     */
    fun createOperationLedger(): AutonomousOperationLedger = object : AutonomousOperationLedger {
        private fun opKey(taskId: String, logicalOperationId: String): String = "$taskId|$logicalOperationId"
        private fun opAad(taskId: String, logicalOperationId: String): String = "op:$taskId:$logicalOperationId"

        private fun decryptOpStrict(entity: AutonomousOperationEntity): LedgerReadResult<AutonomousOperationRecord> {
            val plain = try {
                cipher.decrypt(entity.encryptedPayload, opAad(entity.taskId, entity.logicalOperationId))
            } catch (e: Exception) {
                return LedgerReadResult.Failure(
                    LedgerErrorKind.DECRYPTION_OR_CORRUPTION,
                    "Operation ledger decryption threw for '${entity.logicalOperationId}': ${e.javaClass.simpleName}"
                )
            } ?: return LedgerReadResult.Failure(
                LedgerErrorKind.DECRYPTION_OR_CORRUPTION,
                "Operation ledger record '${entity.logicalOperationId}' failed AES-GCM decryption"
            )
            val decoded = try {
                AapCodec.json.decodeFromString(AutonomousOperationRecord.serializer(), plain)
            } catch (e: Exception) {
                return LedgerReadResult.Failure(
                    LedgerErrorKind.DECRYPTION_OR_CORRUPTION,
                    "Operation ledger record '${entity.logicalOperationId}' JSON corrupted: ${e.javaClass.simpleName}"
                )
            }
            if (decoded.taskId != entity.taskId ||
                decoded.logicalOperationId != entity.logicalOperationId ||
                decoded.idempotencyKey != entity.idempotencyKey ||
                decoded.state.name != entity.state
            ) {
                return LedgerReadResult.Failure(
                    LedgerErrorKind.DECRYPTION_OR_CORRUPTION,
                    "Operation ledger integrity mismatch between row metadata and authenticated payload for '${entity.logicalOperationId}'"
                )
            }
            return LedgerReadResult.Success(decoded)
        }

        private fun toEntity(rec: AutonomousOperationRecord): AutonomousOperationEntity {
            val raw = AapCodec.json.encodeToString(AutonomousOperationRecord.serializer(), rec)
            val enc = cipher.encrypt(raw, opAad(rec.taskId, rec.logicalOperationId))
            return AutonomousOperationEntity(
                opKey = opKey(rec.taskId, rec.logicalOperationId),
                taskId = rec.taskId,
                logicalOperationId = rec.logicalOperationId,
                stepId = rec.stepId,
                operationSequence = rec.operationSequence,
                targetGrantScopeKey = rec.targetGrantScopeKey,
                aapToolName = rec.aapToolName,
                canonicalArgsHash = rec.canonicalArgsHash,
                idempotencyKey = rec.idempotencyKey,
                state = rec.state.name,
                encryptedPayload = enc,
                updatedAtEpochMs = rec.updatedAtEpochMs
            )
        }

        override suspend fun recordPrepared(record: AutonomousOperationRecord): Boolean = runCatching {
            database.withTransaction {
                val existing = dao.getOperationRecord(opKey(record.taskId, record.logicalOperationId))
                if (existing != null) {
                    if (existing.state == AutonomousOperationState.CONFIRMED_SUCCESS.name) return@withTransaction false
                    val dec = decryptOpStrict(existing)
                    if (dec !is LedgerReadResult.Success || dec.value.state == AutonomousOperationState.CONFIRMED_SUCCESS) {
                        return@withTransaction false
                    }
                }
                dao.upsertOperationRecord(toEntity(record))
                true
            }
        }.getOrDefault(false)

        override suspend fun markDispatched(taskId: String, logicalOperationId: String, updatedAtEpochMs: Long): Boolean =
            updateState(taskId, logicalOperationId, allowFromConfirmed = false) {
                it.copy(state = AutonomousOperationState.DISPATCHED, updatedAtEpochMs = updatedAtEpochMs)
            }

        override suspend fun markConfirmedSuccess(
            taskId: String,
            logicalOperationId: String,
            businessObjectId: String?,
            businessRevision: Int?,
            statusCode: String,
            cloudEgressBlocked: Boolean,
            dataClassification: DataClassification?,
            cloudEgressApproved: Boolean,
            egressGrantKeys: Set<String>,
            usedOneTimeEgress: Boolean,
            updatedAtEpochMs: Long
        ): Boolean = updateState(taskId, logicalOperationId, allowFromConfirmed = true) {
            it.copy(
                state = AutonomousOperationState.CONFIRMED_SUCCESS,
                businessObjectId = businessObjectId ?: it.businessObjectId,
                businessRevision = businessRevision ?: it.businessRevision,
                statusCode = statusCode,
                cloudEgressBlocked = cloudEgressBlocked,
                dataClassification = dataClassification ?: it.dataClassification,
                cloudEgressApproved = cloudEgressApproved || it.cloudEgressApproved,
                egressGrantKeys = it.egressGrantKeys + egressGrantKeys,
                usedOneTimeEgress = it.usedOneTimeEgress || usedOneTimeEgress,
                updatedAtEpochMs = updatedAtEpochMs
            )
        }

        override suspend fun markEgressDecision(
            taskId: String,
            logicalOperationId: String,
            approved: Boolean,
            egressGrantKeys: Set<String>,
            usedOneTimeEgress: Boolean,
            updatedAtEpochMs: Long
        ): Boolean = updateState(taskId, logicalOperationId, allowFromConfirmed = true) {
            it.copy(
                cloudEgressBlocked = !approved,
                cloudEgressApproved = approved,
                egressGrantKeys = if (approved) it.egressGrantKeys + egressGrantKeys else emptySet(),
                usedOneTimeEgress = approved && usedOneTimeEgress,
                updatedAtEpochMs = updatedAtEpochMs
            )
        }

        override suspend fun markDefinitelyFailed(
            taskId: String,
            logicalOperationId: String,
            statusCode: String,
            updatedAtEpochMs: Long
        ): Boolean = updateState(taskId, logicalOperationId, allowFromConfirmed = false) {
            it.copy(
                state = AutonomousOperationState.DEFINITELY_FAILED,
                statusCode = statusCode,
                updatedAtEpochMs = updatedAtEpochMs
            )
        }

        override suspend fun markOutcomeUnknown(
            taskId: String,
            logicalOperationId: String,
            statusCode: String,
            updatedAtEpochMs: Long
        ): Boolean = updateState(taskId, logicalOperationId, allowFromConfirmed = false) {
            it.copy(
                state = AutonomousOperationState.OUTCOME_UNKNOWN,
                statusCode = statusCode,
                updatedAtEpochMs = updatedAtEpochMs
            )
        }

        private suspend fun updateState(
            taskId: String,
            logicalOperationId: String,
            allowFromConfirmed: Boolean,
            transform: (AutonomousOperationRecord) -> AutonomousOperationRecord
        ): Boolean = runCatching {
            database.withTransaction {
                val existingEntity = dao.getOperationRecord(opKey(taskId, logicalOperationId)) ?: return@withTransaction false
                val decoded = decryptOpStrict(existingEntity)
                if (decoded !is LedgerReadResult.Success) return@withTransaction false
                val existing = decoded.value
                if (!allowFromConfirmed && existing.state == AutonomousOperationState.CONFIRMED_SUCCESS) {
                    return@withTransaction false
                }
                val updated = transform(existing)
                dao.upsertOperationRecord(toEntity(updated))
                true
            }
        }.getOrDefault(false)

        override suspend fun findByLogicalOperationId(
            taskId: String,
            logicalOperationId: String
        ): LedgerReadResult<AutonomousOperationRecord?> = try {
            val entity = dao.getOperationRecord(opKey(taskId, logicalOperationId))
            if (entity == null) {
                LedgerReadResult.Success(null)
            } else {
                decryptOpStrict(entity)
            }
        } catch (e: Exception) {
            LedgerReadResult.Failure(LedgerErrorKind.READ_ERROR, "Operation ledger query failed: ${e.javaClass.simpleName}")
        }

        override suspend fun findByIdempotencyKey(idempotencyKey: String): LedgerReadResult<AutonomousOperationRecord?> = try {
            val entity = dao.getOperationRecordByIdempotencyKey(idempotencyKey)
            if (entity == null) {
                LedgerReadResult.Success(null)
            } else {
                decryptOpStrict(entity)
            }
        } catch (e: Exception) {
            LedgerReadResult.Failure(LedgerErrorKind.READ_ERROR, "Operation ledger key lookup failed: ${e.javaClass.simpleName}")
        }

        override suspend fun findConfirmedDuplicates(
            taskId: String,
            targetGrantScopeKey: String,
            aapToolName: String,
            canonicalArgsHash: String
        ): LedgerReadResult<List<AutonomousOperationRecord>> {
            return try {
                // Also verify ALL rows for this task decrypt cleanly so a corrupted confirmed row can never be missed!
                val allEntities = dao.listOperationRecordsForTask(taskId)
                val matches = mutableListOf<AutonomousOperationRecord>()
                for (entity in allEntities) {
                    when (val dec = decryptOpStrict(entity)) {
                        is LedgerReadResult.Failure -> return dec
                        is LedgerReadResult.Success -> {
                            val rec = dec.value
                            if (rec.state == AutonomousOperationState.CONFIRMED_SUCCESS &&
                                rec.targetGrantScopeKey == targetGrantScopeKey &&
                                rec.aapToolName == aapToolName &&
                                rec.canonicalArgsHash == canonicalArgsHash
                            ) {
                                matches.add(rec)
                            }
                        }
                    }
                }
                LedgerReadResult.Success(matches)
            } catch (e: Exception) {
                LedgerReadResult.Failure(LedgerErrorKind.READ_ERROR, "Operation ledger duplicate scan failed: ${e.javaClass.simpleName}")
            }
        }

        override suspend fun listForTask(taskId: String): LedgerReadResult<List<AutonomousOperationRecord>> {
            return try {
                val entities = dao.listOperationRecordsForTask(taskId)
                val result = ArrayList<AutonomousOperationRecord>(entities.size)
                for (entity in entities) {
                    when (val dec = decryptOpStrict(entity)) {
                        is LedgerReadResult.Failure -> return dec
                        is LedgerReadResult.Success -> result.add(dec.value)
                    }
                }
                LedgerReadResult.Success(result)
            } catch (e: Exception) {
                LedgerReadResult.Failure(LedgerErrorKind.READ_ERROR, "Operation ledger task listing failed: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun decryptCheckpoint(entity: AutonomousCheckpointEntity): AutonomousTaskCheckpoint? {
        val plain = cipher.decrypt(entity.encryptedPayload, checkpointAad(entity.taskId)) ?: return null
        return runCatching {
            AapCodec.json.decodeFromString(AutonomousTaskCheckpoint.serializer(), plain)
        }.getOrNull()
    }

    suspend fun createConversation(
        conversationId: String,
        rawTitle: String,
        providerFingerprint: String?,
        nowEpochMs: Long = System.currentTimeMillis()
    ): ConversationSummary {
        val cleanTitle = deriveCompactTitle(rawTitle)
        val encryptedTitle = cipher.encrypt(cleanTitle, titleAad(conversationId))
        dao.upsertConversation(
            ConversationEntity(
                conversationId = conversationId,
                encryptedTitle = encryptedTitle,
                createdAtEpochMs = nowEpochMs,
                updatedAtEpochMs = nowEpochMs,
                providerFingerprint = providerFingerprint
            )
        )
        return ConversationSummary(
            conversationId = conversationId,
            title = cleanTitle,
            createdAtEpochMs = nowEpochMs,
            updatedAtEpochMs = nowEpochMs,
            providerFingerprint = providerFingerprint
        )
    }

    /**
     * Persists a chat message and optional privacy-safe tool summaries.
     *
     * Phase 3.5 Section 2.2 & 2.4 guards:
     * - Refuses to recreate a conversation that has been explicitly deleted (tombstone check).
     * - When [createConversationIfMissing] is false (used for assistant updates / post-run writes),
     *   silently skips if the parent conversation no longer exists.
     * - Stores provenance metadata (`providerFingerprint`, `egressGrantKeys`, `usedOneTimeEgress`, `provenanceVersion`)
     *   so future cloud-egress revocations can accurately clean derived content.
     */
    suspend fun saveMessageAndTools(
        conversationId: String,
        messageId: String,
        isUser: Boolean,
        content: String,
        messageStatus: String,
        hasUncertainWrite: Boolean = false,
        noticeCode: String? = null,
        runId: String = "",
        toolRecords: List<ToolExecutionRecord> = emptyList(),
        providerFingerprint: String? = null,
        egressGrantKeys: Set<String> = emptySet(),
        usedOneTimeEgress: Boolean = false,
        memoryProvenanceTokens: Set<String> = emptySet(),
        provenanceVersion: Int = CURRENT_PROVENANCE_VERSION,
        createConversationIfMissing: Boolean = true,
        nowEpochMs: Long = System.currentTimeMillis()
    ): Boolean {
        val encContent = cipher.encrypt(content, messageAad(conversationId, messageId))
        val encodedGrantKeys = egressGrantKeys
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .sorted()
            .joinToString(PROVENANCE_DELIMITER)
        val encodedMemoryProv = memoryProvenanceTokens
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .sorted()
            .joinToString(PROVENANCE_DELIMITER)
        return database.withTransaction {
            if (dao.isConversationDeleted(conversationId) > 0) {
                return@withTransaction false
            }
            val existing = dao.getConversation(conversationId)
            if (existing == null) {
                if (!createConversationIfMissing) {
                    return@withTransaction false
                }
                val title = deriveCompactTitle(content)
                dao.upsertConversation(
                    ConversationEntity(
                        conversationId = conversationId,
                        encryptedTitle = cipher.encrypt(title, titleAad(conversationId)),
                        createdAtEpochMs = nowEpochMs,
                        updatedAtEpochMs = nowEpochMs,
                        providerFingerprint = providerFingerprint
                    )
                )
            } else {
                dao.touchConversation(conversationId, nowEpochMs, providerFingerprint)
            }

            val existingMsg = dao.getMessageById(messageId)
            if (existingMsg != null && existingMsg.redactedByRevocation && messageStatus != "REDACTED") {
                // Phase 3.6 Section 2.4: Never allow a late unredacted write to overwrite a message already redacted by revocation!
                return@withTransaction false
            }

            dao.insertMessage(
                ChatMessageEntity(
                    messageId = messageId,
                    conversationId = conversationId,
                    role = if (isUser) "user" else "assistant",
                    encryptedContent = encContent,
                    createdAtEpochMs = nowEpochMs,
                    messageStatus = messageStatus,
                    hasUncertainWrite = hasUncertainWrite,
                    noticeCode = noticeCode,
                    providerFingerprint = providerFingerprint,
                    egressGrantKeysCsv = encodedGrantKeys,
                    usedOneTimeEgress = usedOneTimeEgress,
                    provenanceVersion = provenanceVersion,
                    redactedByRevocation = messageStatus == "REDACTED",
                    memoryProvenanceCsv = encodedMemoryProv
                )
            )

            if (toolRecords.isNotEmpty()) {
                dao.insertToolSummaries(
                    toolRecords.map { rec ->
                        ToolExecutionSummaryEntity(
                            conversationId = conversationId,
                            messageId = messageId,
                            runId = runId.ifBlank { "history" },
                            toolCallId = rec.toolCallId,
                            appId = rec.appId,
                            appName = rec.appName,
                            toolName = rec.aapToolName,
                            sideEffect = rec.sideEffect.name,
                            status = rec.status,
                            durationMs = rec.durationMs,
                            outcomeUncertain = rec.outcomeUncertain,
                            cloudEgressBlocked = rec.cloudEgressBlocked,
                            deviceName = rec.deviceName,
                            createdAtEpochMs = nowEpochMs
                        )
                    }
                )
            }
            true
        }
    }

    /**
     * Transitions an in-flight STREAMING message to a terminal status (CANCELLED / INTERRUPTED)
     * without ever recreating a deleted conversation (Phase 3.5 Section 2.4).
     */
    suspend fun finalizeStreamingMessage(
        conversationId: String,
        messageId: String,
        terminalStatus: String,
        partialContent: String
    ): Boolean = database.withTransaction {
        if (dao.isConversationDeleted(conversationId) > 0) return@withTransaction false
        if (dao.getConversation(conversationId) == null) return@withTransaction false
        val enc = cipher.encrypt(partialContent, messageAad(conversationId, messageId))
        dao.finalizeStreamingMessage(messageId, terminalStatus, enc) > 0
    }

    /**
     * Phase 3.6 Section 2.4: Immediately redacts an in-flight streaming placeholder message in Room
     * (`""` + `REDACTED` + `redactedByRevocation = 1`), guaranteeing partial streaming text is NEVER
     * persisted on authorization revocation and late unredacted callbacks are blocked transactionally.
     */
    suspend fun forceRedactMessage(
        conversationId: String,
        messageId: String,
        noticeCode: String = NOTICE_REDACTED_ON_REVOCATION
    ): Boolean = database.withTransaction {
        if (dao.isConversationDeleted(conversationId) > 0) return@withTransaction false
        if (dao.getConversation(conversationId) == null) return@withTransaction false
        val emptyEnc = cipher.encrypt("", messageAad(conversationId, messageId))
        dao.forceRedactMessage(conversationId, messageId, emptyEnc, noticeCode) > 0
    }

    /**
     * Phase 3.5 Section 2.2 & Phase 3.6 Section 2.4:
     * Redacts persisted derived assistant content affected by revoked cloud egress grants.
     * - Affects assistant messages whose recorded egress provenance intersects [revokedGrantKeys] or is no longer in [currentGrants],
     *   OR that relied on one-time cloud egress (`usedOneTimeEgress == true`),
     *   OR that are currently in-flight (`messageStatus == "STREAMING"`, unknown/incomplete provenance).
     * - Applies conservative cleanup to legacy Phase 3.4 assistant rows with unknown provenance (`provenanceVersion == 0`).
     * - Preserves unrelated conversations/messages (e.g., general chat with `provenanceVersion >= 1` and empty grant keys)
     *   and preserves ALL user messages & business APP data.
     */
    suspend fun redactDerivedHistoryForRevokedGrants(
        revokedGrantKeys: Set<String>,
        currentGrants: Set<String>
    ): RevocationHistoryCleanupResult = database.withTransaction {
        val candidates = dao.listNonRedactedAssistantMessages()
        var redactedCount = 0
        val affectedConvIds = mutableSetOf<String>()
        val redactedMsgIds = mutableSetOf<String>()

        for (msg in candidates) {
            val recordedKeys = msg.egressGrantKeysCsv
                .split(PROVENANCE_DELIMITER)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()

            val shouldRedact = when {
                msg.messageStatus == "STREAMING" -> true // Phase 3.6 Section 2.4: never skip in-flight streaming placeholders!
                msg.provenanceVersion <= 0 -> true // Conservative cleanup for unknown-provenance legacy rows
                msg.usedOneTimeEgress -> true
                recordedKeys.any { it in revokedGrantKeys || it !in currentGrants } -> true
                else -> false
            }
            if (shouldRedact) {
                val emptyCiphertext = cipher.encrypt("", messageAad(msg.conversationId, msg.messageId))
                dao.redactMessage(
                    messageId = msg.messageId,
                    encryptedContent = emptyCiphertext,
                    noticeCode = NOTICE_REDACTED_ON_REVOCATION
                )
                redactedCount += 1
                affectedConvIds.add(msg.conversationId)
                redactedMsgIds.add(msg.messageId)
            }
        }
        // Phase 3.9: Also redact affected autonomous checkpoints so revoked cloud data never lingers!
        val checkpointCandidates = dao.listNonRedactedCheckpoints()
        for (cp in checkpointCandidates) {
            val cpKeys = cp.egressGrantKeysCsv
                .split(PROVENANCE_DELIMITER)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
            val shouldRedactCp = cp.usedOneTimeEgress || cpKeys.any { it in revokedGrantKeys || it !in currentGrants }
            if (shouldRedactCp) {
                val emptyCp = cipher.encrypt("", checkpointAad(cp.taskId))
                dao.redactCheckpoint(cp.taskId, emptyCp)
                affectedConvIds.add(cp.conversationId)
            }
        }
        RevocationHistoryCleanupResult(
            redactedMessageCount = redactedCount,
            affectedConversationIds = affectedConvIds,
            redactedMessageIds = redactedMsgIds
        )
    }

    /**
     * Phase 3.6 Section 11.4: Redacts persisted derived assistant messages that depended on a
     * revoked, disabled, updated, or deleted long-term memory (plus in-flight STREAMING placeholders).
     */
    suspend fun redactDerivedHistoryForRevokedMemory(
        memoryId: String,
        revokedRevision: Int? = null
    ): RevocationHistoryCleanupResult = database.withTransaction {
        val candidates = dao.listNonRedactedAssistantMessages()
        var redactedCount = 0
        val affectedConvIds = mutableSetOf<String>()
        val redactedMsgIds = mutableSetOf<String>()
        val targetPrefix = "$memoryId:"
        val exactRevToken = revokedRevision?.let { "$memoryId:r$it" }

        for (msg in candidates) {
            val tokens = msg.memoryProvenanceCsv
                .split(PROVENANCE_DELIMITER)
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            val matchesMemory = if (exactRevToken != null) {
                tokens.any { it == exactRevToken || it == memoryId }
            } else {
                tokens.any { it == memoryId || it.startsWith(targetPrefix) }
            }
            val shouldRedact = matchesMemory || msg.messageStatus == "STREAMING"
            if (shouldRedact) {
                val emptyCiphertext = cipher.encrypt("", messageAad(msg.conversationId, msg.messageId))
                dao.redactMessage(
                    messageId = msg.messageId,
                    encryptedContent = emptyCiphertext,
                    noticeCode = NOTICE_REDACTED_ON_REVOCATION
                )
                redactedCount += 1
                affectedConvIds.add(msg.conversationId)
                redactedMsgIds.add(msg.messageId)
            }
        }
        // Phase 3.9: Redact any autonomous checkpoints that relied on the revoked/updated/deleted memory.
        val cpCandidates = dao.listNonRedactedCheckpoints()
        for (cp in cpCandidates) {
            val tokens = cp.memoryProvenanceCsv
                .split(PROVENANCE_DELIMITER)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            val matches = if (exactRevToken != null) {
                tokens.any { it == exactRevToken || it == memoryId }
            } else {
                tokens.any { it == memoryId || it.startsWith(targetPrefix) }
            }
            if (matches || cp.usedOneTimeMemory) {
                val emptyCp = cipher.encrypt("", checkpointAad(cp.taskId))
                dao.redactCheckpoint(cp.taskId, emptyCp)
                affectedConvIds.add(cp.conversationId)
            }
        }
        RevocationHistoryCleanupResult(
            redactedMessageCount = redactedCount,
            affectedConversationIds = affectedConvIds,
            redactedMessageIds = redactedMsgIds
        )
    }

    suspend fun loadConversationMessages(conversationId: String): List<PersistedChatMessage> {
        val msgRows = dao.getMessagesForConversation(conversationId)
        val toolRowsByMsg = dao.getToolSummariesForConversation(conversationId).groupBy { it.messageId }
        return msgRows.map { row ->
            val decrypted = cipher.decrypt(row.encryptedContent, messageAad(conversationId, row.messageId)).orEmpty()
            val tools = toolRowsByMsg[row.messageId].orEmpty().map { t ->
                ToolExecutionRecord(
                    toolCallId = t.toolCallId,
                    appId = t.appId,
                    appName = t.appName,
                    aapToolName = t.toolName,
                    modelAlias = t.toolName,
                    sideEffect = runCatching { SideEffect.valueOf(t.sideEffect) }.getOrDefault(SideEffect.READ_ONLY),
                    argumentKeys = emptyList(),
                    status = t.status,
                    outcomeUncertain = t.outcomeUncertain,
                    cloudEgressBlocked = t.cloudEgressBlocked,
                    durationMs = t.durationMs,
                    timestampIso = Instant.ofEpochMilli(t.createdAtEpochMs).toString(),
                    deviceName = t.deviceName
                )
            }
            PersistedChatMessage(
                messageId = row.messageId,
                conversationId = row.conversationId,
                isUser = row.role == "user",
                content = decrypted,
                createdAtEpochMs = row.createdAtEpochMs,
                messageStatus = row.messageStatus,
                hasUncertainWrite = row.hasUncertainWrite,
                noticeCode = row.noticeCode,
                toolRecords = tools,
                providerFingerprint = row.providerFingerprint,
                egressGrantKeys = row.egressGrantKeysCsv
                    .split(PROVENANCE_DELIMITER)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toSet(),
                usedOneTimeEgress = row.usedOneTimeEgress,
                provenanceVersion = row.provenanceVersion,
                redactedByRevocation = row.redactedByRevocation,
                memoryProvenanceTokens = row.memoryProvenanceCsv
                    .split(PROVENANCE_DELIMITER)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toSet()
            )
        }
    }

    suspend fun renameConversation(conversationId: String, newTitle: String): Boolean {
        val clean = deriveCompactTitle(newTitle)
        val enc = cipher.encrypt(clean, titleAad(conversationId))
        return database.withTransaction {
            if (dao.isConversationDeleted(conversationId) > 0 || dao.getConversation(conversationId) == null) {
                return@withTransaction false
            }
            dao.updateConversationTitle(conversationId, enc, System.currentTimeMillis())
            true
        }
    }

    suspend fun deleteConversation(conversationId: String) {
        val now = System.currentTimeMillis()
        database.withTransaction {
            dao.insertDeletedTombstone(DeletedConversationEntity(conversationId, now))
            dao.deleteCheckpointsForConversation(conversationId)
            dao.deleteConversation(conversationId)
        }
    }

    suspend fun clearAllConversations() {
        val now = System.currentTimeMillis()
        database.withTransaction {
            val allIds = dao.listAllConversationIds()
            for (id in allIds) {
                dao.insertDeletedTombstone(DeletedConversationEntity(id, now))
            }
            dao.deleteAllCheckpoints()
            dao.deleteAllConversations()
        }
    }

    private fun titleAad(conversationId: String): String = "conv:$conversationId:title"
    private fun messageAad(conversationId: String, messageId: String): String = "msg:$conversationId:$messageId"
    private fun checkpointAad(taskId: String): String = "cp:$taskId"

    companion object {
        const val MAX_TITLE_CHARS = 36
        const val DEFAULT_FALLBACK_TITLE = "Chat"
        const val CURRENT_PROVENANCE_VERSION = 1
        const val NOTICE_REDACTED_ON_REVOCATION = "HISTORY_REDACTED_ON_REVOCATION"
        private const val PROVENANCE_DELIMITER = ","

        fun deriveCompactTitle(raw: String): String {
            val singleLine = raw.replace(Regex("\\s+"), " ").trim()
            if (singleLine.isEmpty()) return DEFAULT_FALLBACK_TITLE
            return if (singleLine.length <= MAX_TITLE_CHARS) {
                singleLine
            } else {
                singleLine.take(MAX_TITLE_CHARS - 1).trimEnd() + "…"
            }
        }
    }
}
