package com.paos.notes.data

import androidx.room.withTransaction
import com.paos.protocol.AapCodec
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapException
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

data class IdempotentCreateResult(
    val output: JsonObject,
    val replayed: Boolean
)

data class NotesPage(
    val items: List<NoteEntity>,
    val totalCount: Int,
    val hasMore: Boolean,
    val nextOffset: Int?
)

/**
 * Shared business logic & Room data source used by BOTH:
 * 1. Notes APP Compose UI (manual user operations)
 * 2. NotesAgentService AAP tools (notes.create, notes.list, notes.get)
 */
class NotesRepository(private val database: NotesDatabase) {
    private val noteDao = database.noteDao()
    private val idempotencyDao = database.idempotencyDao()

    fun observeAllNotes(): Flow<List<NoteEntity>> = noteDao.observeAll()

    suspend fun createNoteManual(title: String, content: String): NoteEntity {
        validateTitleAndContent(title, content)
        val nowMs = System.currentTimeMillis()
        val nowIso = formatLocalOffsetIso(nowMs)
        val note = NoteEntity(
            noteId = UUID.randomUUID().toString(),
            title = title.trim(),
            content = content,
            createdAtEpochMs = nowMs,
            createdAtIso = nowIso,
            updatedAtIso = nowIso
        )
        noteDao.insert(note)
        return note
    }

    /**
     * Executes idempotency lookup, note insertion, and idempotency record persistence
     * inside a SINGLE atomic Room database transaction.
     */
    suspend fun createNoteIdempotent(
        callerId: String,
        toolName: String,
        idempotencyKey: String,
        canonicalArgsHash: String,
        title: String,
        content: String
    ): IdempotentCreateResult {
        validateTitleAndContent(title, content)

        return database.withTransaction {
            val existing = idempotencyDao.find(callerId, toolName, idempotencyKey)
            if (existing != null) {
                if (existing.requestHash == canonicalArgsHash) {
                    val savedOutput = AapCodec.json.parseToJsonElement(existing.responseJson).jsonObject
                    return@withTransaction IdempotentCreateResult(output = savedOutput, replayed = true)
                } else {
                    throw AapException(
                        errorType = AapErrorType.IDEMPOTENCY_CONFLICT,
                        message = "Idempotency key '$idempotencyKey' was already used with different arguments",
                        details = buildJsonObject {
                            put("idempotencyKey", idempotencyKey)
                        }
                    )
                }
            }

            val nowMs = System.currentTimeMillis()
            val nowIso = formatLocalOffsetIso(nowMs)
            val note = NoteEntity(
                noteId = UUID.randomUUID().toString(),
                title = title.trim(),
                content = content,
                createdAtEpochMs = nowMs,
                createdAtIso = nowIso,
                updatedAtIso = nowIso
            )
            val output = buildJsonObject {
                put("noteId", note.noteId)
                put("title", note.title)
                put("createdAt", note.createdAtIso)
            }
            val outputJson = AapCodec.json.encodeToString(JsonObject.serializer(), output)

            noteDao.insert(note)
            idempotencyDao.insert(
                IdempotencyRecordEntity(
                    callerId = callerId,
                    toolName = toolName,
                    idempotencyKey = idempotencyKey,
                    requestHash = canonicalArgsHash,
                    responseJson = outputJson,
                    createdAtEpochMs = nowMs
                )
            )
            IdempotentCreateResult(output = output, replayed = false)
        }
    }

    suspend fun listNotes(limit: Int = DEFAULT_LIST_LIMIT, offset: Int = 0): NotesPage {
        val boundedLimit = limit.coerceIn(1, MAX_LIST_LIMIT)
        val boundedOffset = offset.coerceIn(0, MAX_LIST_OFFSET)
        val total = noteDao.countAll()
        val items = noteDao.listPage(boundedLimit, boundedOffset)
        val hasMore = boundedOffset + items.size < total
        return NotesPage(
            items = items,
            totalCount = total,
            hasMore = hasMore,
            nextOffset = if (hasMore) boundedOffset + items.size else null
        )
    }

    suspend fun getNote(noteId: String): NoteEntity? = noteDao.getById(noteId)

    suspend fun deleteNoteManual(noteId: String): Boolean {
        val cleanId = noteId.trim()
        if (cleanId.isEmpty()) return false
        return noteDao.deleteById(cleanId) > 0
    }

    /**
     * Deletes a single note transactionally with idempotency record persistence.
     * - Replays saved receipt when the same (callerId, toolName, idempotencyKey, argsHash) is retried.
     * - Rejects with [AapErrorType.BUSINESS_REJECTED] if the note does not exist (never records false success).
     */
    suspend fun deleteNoteIdempotent(
        callerId: String,
        toolName: String,
        idempotencyKey: String,
        canonicalArgsHash: String,
        noteId: String
    ): IdempotentCreateResult {
        val cleanId = noteId.trim()
        if (cleanId.isEmpty()) {
            throw AapException(
                errorType = AapErrorType.INVALID_ARGUMENTS,
                message = "Field 'noteId' must not be blank"
            )
        }
        return database.withTransaction {
            val existing = idempotencyDao.find(callerId, toolName, idempotencyKey)
            if (existing != null) {
                if (existing.requestHash == canonicalArgsHash) {
                    val savedOutput = AapCodec.json.parseToJsonElement(existing.responseJson).jsonObject
                    return@withTransaction IdempotentCreateResult(output = savedOutput, replayed = true)
                } else {
                    throw AapException(
                        errorType = AapErrorType.IDEMPOTENCY_CONFLICT,
                        message = "Idempotency key '$idempotencyKey' was already used with different arguments",
                        details = buildJsonObject {
                            put("idempotencyKey", idempotencyKey)
                        }
                    )
                }
            }

            val deletedRows = noteDao.deleteById(cleanId)
            if (deletedRows == 0) {
                throw AapException(
                    errorType = AapErrorType.BUSINESS_REJECTED,
                    message = "Note not found for noteId='$cleanId'",
                    details = buildJsonObject {
                        put("reason", "NOT_FOUND")
                        put("noteId", cleanId)
                        put("mutated", false)
                    }
                )
            }

            val nowMs = System.currentTimeMillis()
            val nowIso = formatLocalOffsetIso(nowMs)
            val output = buildJsonObject {
                put("noteId", cleanId)
                put("deleted", true)
                put("deletedAt", nowIso)
            }
            val outputJson = AapCodec.json.encodeToString(JsonObject.serializer(), output)
            idempotencyDao.insert(
                IdempotencyRecordEntity(
                    callerId = callerId,
                    toolName = toolName,
                    idempotencyKey = idempotencyKey,
                    requestHash = canonicalArgsHash,
                    responseJson = outputJson,
                    createdAtEpochMs = nowMs
                )
            )
            IdempotentCreateResult(output = output, replayed = false)
        }
    }

    private fun formatLocalOffsetIso(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs)
            .atZone(ZoneId.systemDefault())
            .withNano(0)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    private fun validateTitleAndContent(title: String, content: String) {
        if (title.isBlank()) {
            throw AapException(
                errorType = AapErrorType.INVALID_ARGUMENTS,
                message = "Note title must not be blank"
            )
        }
        if (title.length > MAX_TITLE_LENGTH) {
            throw AapException(
                errorType = AapErrorType.INVALID_ARGUMENTS,
                message = "Note title exceeds max length of $MAX_TITLE_LENGTH characters"
            )
        }
        if (content.length > MAX_CONTENT_LENGTH) {
            throw AapException(
                errorType = AapErrorType.INVALID_ARGUMENTS,
                message = "Note content exceeds max length of $MAX_CONTENT_LENGTH characters"
            )
        }
    }

    companion object {
        const val MAX_TITLE_LENGTH = 200
        const val MAX_CONTENT_LENGTH = 16_384
        const val DEFAULT_LIST_LIMIT = 20
        const val MAX_LIST_LIMIT = 50
        const val MAX_LIST_OFFSET = 10_000
    }
}
