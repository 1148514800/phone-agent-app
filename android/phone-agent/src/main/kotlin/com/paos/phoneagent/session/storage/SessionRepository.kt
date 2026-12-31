package com.paos.phoneagent.session.storage

import androidx.room.withTransaction
import com.paos.agent.core.ToolExecutionRecord
import com.paos.agent.core.PersistedPendingWriteSummary
import com.paos.agent.core.autonomous.EntryLookup
import com.paos.agent.core.autonomous.EntryRecovery
import com.paos.agent.core.autonomous.AutonomousOperationLedger
import com.paos.agent.core.autonomous.AutonomousOperationRecord
import com.paos.agent.core.autonomous.AutonomousOperationState
import com.paos.agent.core.autonomous.BusinessOutcome
import com.paos.agent.core.autonomous.AutonomousTaskCheckpoint
import com.paos.agent.core.autonomous.LedgerErrorKind
import com.paos.agent.core.autonomous.LedgerReadResult
import com.paos.protocol.AapCodec
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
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

    fun observeConversations(): Flow<List<ConversationSummary>> = flow {
        // A message touches updatedAt, not the title. Reuse only successful decryptions from
        // the immediately preceding emission of this collector, with identical AAD and ciphertext.
        var previous = emptyMap<String, Pair<String, String>>()
        dao.observeAllConversations().collect { rows ->
            val next = HashMap<String, Pair<String, String>>(rows.size)
            val summaries = rows.map { row ->
                val id = row.conversationId
                val cached = previous[id]?.takeIf { it.first == row.encryptedTitle }
                    ?: cipher.decrypt(row.encryptedTitle, titleAad(id))?.let { row.encryptedTitle to it }
                if (cached != null) next[id] = cached
                ConversationSummary(
                    conversationId = id,
                    title = cached?.second?.ifBlank { DEFAULT_FALLBACK_TITLE } ?: DEFAULT_FALLBACK_TITLE,
                    createdAtEpochMs = row.createdAtEpochMs,
                    updatedAtEpochMs = row.updatedAtEpochMs,
                    providerFingerprint = row.providerFingerprint
                )
            }
            previous = next
            emit(summaries)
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

    /** No Binder calls inside the transaction. Any failed update rolls back both encrypted records. */
    suspend fun confirmEntry(summary: PersistedPendingWriteSummary, proof: EntryLookup): Boolean =
        database.withTransaction {
            check(proof.requestedId == com.paos.expense.EntryReview.entryId(
                summary.idempotencyKey,checkNotNull(summary.entryHash)))
            val op = EntryRecovery.confirm(createOperationLedger(),summary,proof) ?: error("Entry not verified")
            val id = op.taskId
            check(dao.isCheckpointDeleted(id) == 0)
            val existing = dao.getCheckpointById(id)
            if (existing == null) {
                // Pre-0.8.4 Fast Path and death before the first checkpoint have no saved plan.
                check(op.stepId == "fast-prior" || op.stepId == "direct")
            } else {
                check(!existing.redactedByRevocation)
                val checkpoint = checkNotNull(decryptCheckpoint(existing))
                check(checkpoint.conversationId == existing.conversationId)
                check(saveAutonomousCheckpoint(EntryRecovery.repair(checkpoint,op)))
            }
            check(proof.current())
            true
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
                // Reserve an operation exactly once. In-flight and uncertain rows are
                // barriers too, and a corrupt row must never be overwritten.
                if (dao.getOperationRecord(opKey(record.taskId, record.logicalOperationId)) != null)
                    return@withTransaction false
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
            updatedAtEpochMs: Long,
            businessOutcome: BusinessOutcome?
        ): Boolean = updateState(taskId, logicalOperationId, allowFromConfirmed = true) {
            it.copy(
                state = AutonomousOperationState.CONFIRMED_SUCCESS,
                businessOutcome = businessOutcome ?: it.businessOutcome,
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
        ): LedgerReadResult<List<AutonomousOperationRecord>> = when (val records = listForTask(taskId)) {
            // Validate every encrypted row before filtering, including unrelated tool records.
            is LedgerReadResult.Failure -> records
            is LedgerReadResult.Success -> LedgerReadResult.Success(records.value.filter { rec ->
                rec.state == AutonomousOperationState.CONFIRMED_SUCCESS && rec.targetGrantScopeKey == targetGrantScopeKey &&
                    rec.aapToolName == aapToolName && rec.canonicalArgsHash == canonicalArgsHash
            })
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
        val created = database.withTransaction {
            check(dao.isConversationDeleted(conversationId) == 0) { "Conversation was deleted" }
            val createdAt = dao.getConversation(conversationId)?.createdAtEpochMs ?: nowEpochMs
            dao.upsertConversation(ConversationEntity(conversationId, encryptedTitle, createdAt, nowEpochMs, providerFingerprint))
            createdAt
        }
        return ConversationSummary(
            conversationId = conversationId,
            title = cleanTitle,
            createdAtEpochMs = created,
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
        val redacted = messageStatus == "REDACTED"
        val body = if (redacted) "" else content
        val encContent = cipher.encrypt(body, messageAad(conversationId, messageId))
        val encodedGrantKeys = egressGrantKeys.encodedProvenance()
        val encodedMemoryProv = memoryProvenanceTokens.encodedProvenance()
        return database.withTransaction {
            if (dao.isConversationDeleted(conversationId) > 0) {
                return@withTransaction false
            }
            val previous = dao.getMessageById(messageId)
            if (previous != null) {
                if (previous.conversationId != conversationId || previous.role != (if (isUser) "user" else "assistant")) return@withTransaction false
                if (previous.redactedByRevocation && messageStatus != "REDACTED") return@withTransaction false
                if (messageStatus == "STREAMING" && previous.messageStatus != "STREAMING") return@withTransaction false
            }
            val existing = dao.getConversation(conversationId)
            if (existing == null) {
                if (!createConversationIfMissing) {
                    return@withTransaction false
                }
                val title = deriveCompactTitle(body)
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

            dao.insertMessage(
                ChatMessageEntity(
                    messageId = messageId,
                    conversationId = conversationId,
                    role = if (isUser) "user" else "assistant",
                    encryptedContent = encContent,
                    createdAtEpochMs = previous?.createdAtEpochMs ?: nowEpochMs,
                    messageStatus = messageStatus,
                    hasUncertainWrite = hasUncertainWrite,
                    noticeCode = noticeCode,
                    providerFingerprint = providerFingerprint,
                    egressGrantKeysCsv = encodedGrantKeys,
                    usedOneTimeEgress = usedOneTimeEgress,
                    provenanceVersion = provenanceVersion,
                    redactedByRevocation = redacted,
                    memoryProvenanceCsv = encodedMemoryProv
                )
            )

            // Summaries have generated IDs, so REPLACE on the message alone cannot deduplicate them.
            if (previous != null) dao.deleteToolSummaries(conversationId, messageId)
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
        if (terminalStatus != "CANCELLED" && terminalStatus != "INTERRUPTED") return@withTransaction false
        if (dao.isConversationDeleted(conversationId) > 0) return@withTransaction false
        if (dao.getConversation(conversationId) == null) return@withTransaction false
        val enc = cipher.encrypt(partialContent, messageAad(conversationId, messageId))
        dao.finalizeStreamingMessage(conversationId, messageId, terminalStatus, enc) > 0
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
    ): RevocationHistoryCleanupResult {
        fun revoked(csv: String) = csv.tokens().any { it in revokedGrantKeys || it !in currentGrants }
        return redactHistory(
            messageMatches = { it.provenanceVersion <= 0 || it.usedOneTimeEgress || revoked(it.egressGrantKeysCsv) },
            checkpointMatches = { it.usedOneTimeEgress || revoked(it.egressGrantKeysCsv) }
        )
    }

    suspend fun redactDerivedHistoryForRevokedMemory(
        memoryId: String,
        revokedRevision: Int? = null
    ): RevocationHistoryCleanupResult {
        val prefix = "$memoryId:"
        val exact = revokedRevision?.let { "${prefix}r$it" }
        fun revoked(csv: String) = csv.tokens().any {
            it == memoryId || if (exact == null) it.startsWith(prefix) else it == exact
        }
        return redactHistory(
            messageMatches = { revoked(it.memoryProvenanceCsv) },
            checkpointMatches = { it.usedOneTimeMemory || revoked(it.memoryProvenanceCsv) }
        )
    }

    // Streaming placeholders have incomplete provenance and must always be scrubbed.
    private suspend fun redactHistory(
        messageMatches: (MessageProvenance) -> Boolean,
        checkpointMatches: (CheckpointProvenance) -> Boolean
    ): RevocationHistoryCleanupResult = database.withTransaction {
        val conversations = mutableSetOf<String>()
        val messages = mutableSetOf<String>()
        for (msg in dao.listNonRedactedAssistantMessages()) {
            if (msg.messageStatus != "STREAMING" && !messageMatches(msg)) continue
            val empty = cipher.encrypt("", messageAad(msg.conversationId, msg.messageId))
            dao.redactMessage(msg.messageId, empty, NOTICE_REDACTED_ON_REVOCATION)
            conversations.add(msg.conversationId)
            messages.add(msg.messageId)
        }
        for (cp in dao.listNonRedactedCheckpoints()) {
            if (!checkpointMatches(cp)) continue
            dao.redactCheckpoint(cp.taskId, cipher.encrypt("", checkpointAad(cp.taskId)))
            conversations.add(cp.conversationId)
        }
        RevocationHistoryCleanupResult(messages.size, conversations, messages)
    }

    private fun String.tokens() = splitToSequence(PROVENANCE_DELIMITER).map { it.trim() }.filter { it.isNotEmpty() }
    private fun Set<String>.encodedProvenance() =
        map { it.trim() }.filter { it.isNotEmpty() }.sorted().joinToString(PROVENANCE_DELIMITER)

    suspend fun loadConversationMessages(conversationId: String): List<PersistedChatMessage> {
        val msgRows = dao.getMessagesForConversation(conversationId)
        val toolRowsByMsg = dao.getToolSummariesForConversation(conversationId).groupBy { it.messageId }
        return msgRows.map { row ->
            val decrypted = if (row.redactedByRevocation) "" else cipher.decrypt(row.encryptedContent, messageAad(conversationId, row.messageId)).orEmpty()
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
                egressGrantKeys = row.egressGrantKeysCsv.tokens().toSet(),
                usedOneTimeEgress = row.usedOneTimeEgress,
                provenanceVersion = row.provenanceVersion,
                redactedByRevocation = row.redactedByRevocation,
                memoryProvenanceTokens = row.memoryProvenanceCsv.tokens().toSet()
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
            dao.markAllConversationsDeleted(now)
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
