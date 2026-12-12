package com.paos.calendar.data

import androidx.room.withTransaction
import com.paos.protocol.AapCodec
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

data class IdempotentWriteResult(
    val output: JsonObject,
    val replayed: Boolean
)

data class CalendarEventPage(
    val items: List<CalendarEventEntity>,
    val totalCount: Int,
    val hasMore: Boolean,
    val nextOffset: Int?
)

sealed class ManualWriteOutcome {
    data class Saved(val event: CalendarEventEntity, val hadConflicts: Boolean) : ManualWriteOutcome()
    data class ConflictDetected(val conflicts: List<CalendarEventEntity>) : ManualWriteOutcome()
    data class RevisionMismatch(val currentRevision: Long) : ManualWriteOutcome()
}

/**
 * Shared business logic & Room data source used identically by BOTH:
 * 1. PAOS Calendar Compose UI (manual standalone usage)
 * 2. CalendarAgentService AAP v0.1 tools (`calendar.list`, `calendar.get`, `calendar.create`, `calendar.update`)
 *
 * All write operations serialize via [writeMutex] + Room [withTransaction] so conflict checks,
 * optimistic revision updates, and idempotency persistence never race under concurrent writes.
 */
class CalendarRepository(private val database: CalendarDatabase) {
    private val eventDao = database.eventDao()
    private val idempotencyDao = database.idempotencyDao()
    private val writeMutex = Mutex()

    fun observeAllEvents(): Flow<List<CalendarEventEntity>> = eventDao.observeAll()

    suspend fun getEvent(eventId: String): CalendarEventEntity? = eventDao.getById(eventId.trim())

    suspend fun listEvents(
        rangeStartIso: String,
        rangeEndIso: String,
        limit: Int = DEFAULT_LIST_LIMIT,
        offset: Int = 0
    ): CalendarEventPage {
        val startInstant = CalendarTimeUtils.parseOffsetDateTimeStrict(rangeStartIso, "rangeStart").toInstant()
        val endInstant = CalendarTimeUtils.parseOffsetDateTimeStrict(rangeEndIso, "rangeEnd").toInstant()
        CalendarTimeUtils.validateQueryRange(startInstant, endInstant)

        val boundedLimit = limit.coerceIn(1, MAX_LIST_LIMIT)
        val boundedOffset = offset.coerceIn(0, MAX_LIST_OFFSET)
        val startMs = startInstant.toEpochMilli()
        val endMs = endInstant.toEpochMilli()

        val total = eventDao.countInRange(startMs, endMs)
        val items = eventDao.listInRangePage(startMs, endMs, boundedLimit, boundedOffset)
        val hasMore = boundedOffset + items.size < total
        return CalendarEventPage(
            items = items,
            totalCount = total,
            hasMore = hasMore,
            nextOffset = if (hasMore) boundedOffset + items.size else null
        )
    }

    /**
     * Manual UI event creation sharing the exact same conflict detection & transaction rules as AAP tools.
     */
    suspend fun createEventManual(
        title: String,
        description: String = "",
        startInstant: Instant,
        endInstant: Instant,
        zoneId: ZoneId,
        allowOverlap: Boolean = false
    ): ManualWriteOutcome {
        val cleanTitle = validateTitle(title)
        val cleanDesc = validateDescription(description)
        CalendarTimeUtils.validateEventInterval(startInstant, endInstant)

        val normStart = CalendarTimeUtils.normalizeToSecondPrecision(startInstant)
        val normEnd = CalendarTimeUtils.normalizeToSecondPrecision(endInstant)
        val startMs = normStart.toEpochMilli()
        val endMs = normEnd.toEpochMilli()

        return writeMutex.withLock {
            database.withTransaction {
                val conflicts = eventDao.findOverlapping(startMs, endMs, excludeEventId = null)
                if (conflicts.isNotEmpty() && !allowOverlap) {
                    return@withTransaction ManualWriteOutcome.ConflictDetected(conflicts)
                }

                val nowMs = System.currentTimeMillis()
                val nowIso = CalendarTimeUtils.formatIsoWithOffset(Instant.ofEpochMilli(nowMs), zoneId)
                val entity = CalendarEventEntity(
                    eventId = UUID.randomUUID().toString(),
                    title = cleanTitle,
                    description = cleanDesc,
                    startEpochMs = startMs,
                    endEpochMs = endMs,
                    startAtIso = CalendarTimeUtils.formatIsoWithOffset(normStart, zoneId),
                    endAtIso = CalendarTimeUtils.formatIsoWithOffset(normEnd, zoneId),
                    timeZone = zoneId.id,
                    createdAtEpochMs = nowMs,
                    createdAtIso = nowIso,
                    updatedAtEpochMs = nowMs,
                    updatedAtIso = nowIso,
                    revision = 1L
                )
                eventDao.insert(entity)
                ManualWriteOutcome.Saved(event = entity, hadConflicts = conflicts.isNotEmpty())
            }
        }
    }

    /**
     * Manual UI event edit sharing optimistic revision check, conflict detection, and transaction rules.
     */
    suspend fun updateEventManual(
        eventId: String,
        expectedRevision: Long,
        title: String,
        description: String,
        startInstant: Instant,
        endInstant: Instant,
        zoneId: ZoneId,
        allowOverlap: Boolean = false
    ): ManualWriteOutcome {
        val cleanId = validateEventId(eventId)
        val cleanTitle = validateTitle(title)
        val cleanDesc = validateDescription(description)
        CalendarTimeUtils.validateEventInterval(startInstant, endInstant)

        val startMs = startInstant.toEpochMilli()
        val endMs = endInstant.toEpochMilli()

        return writeMutex.withLock {
            database.withTransaction {
                val existing = eventDao.getById(cleanId)
                    ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Calendar event not found for eventId='$cleanId'")
                if (existing.revision != expectedRevision) {
                    return@withTransaction ManualWriteOutcome.RevisionMismatch(existing.revision)
                }

                val conflicts = eventDao.findOverlapping(startMs, endMs, excludeEventId = existing.eventId)
                if (conflicts.isNotEmpty() && !allowOverlap) {
                    return@withTransaction ManualWriteOutcome.ConflictDetected(conflicts)
                }

                val nowMs = System.currentTimeMillis()
                val nowIso = CalendarTimeUtils.formatIsoWithOffset(Instant.ofEpochMilli(nowMs), zoneId)
                val newRevision = existing.revision + 1L
                val startIso = CalendarTimeUtils.formatIsoWithOffset(startInstant, zoneId)
                val endIso = CalendarTimeUtils.formatIsoWithOffset(endInstant, zoneId)

                val updatedRows = eventDao.updateWithExpectedRevision(
                    eventId = existing.eventId,
                    expectedRevision = expectedRevision,
                    newRevision = newRevision,
                    title = cleanTitle,
                    description = cleanDesc,
                    startEpochMs = startMs,
                    endEpochMs = endMs,
                    startAtIso = startIso,
                    endAtIso = endIso,
                    timeZone = zoneId.id,
                    updatedAtEpochMs = nowMs,
                    updatedAtIso = nowIso
                )
                if (updatedRows != 1) {
                    val latest = eventDao.getById(existing.eventId)
                    return@withTransaction ManualWriteOutcome.RevisionMismatch(latest?.revision ?: existing.revision)
                }

                ManualWriteOutcome.Saved(
                    event = existing.copy(
                        title = cleanTitle,
                        description = cleanDesc,
                        startEpochMs = startMs,
                        endEpochMs = endMs,
                        startAtIso = startIso,
                        endAtIso = endIso,
                        timeZone = zoneId.id,
                        updatedAtEpochMs = nowMs,
                        updatedAtIso = nowIso,
                        revision = newRevision
                    ),
                    hadConflicts = conflicts.isNotEmpty()
                )
            }
        }
    }

    /**
     * AAP `calendar.create` with serialized transactional conflict detection + idempotency-first lookup.
     *
     * Output contains ONLY privacy-safe metadata (no private titles or descriptions), matching
     * `DataClassification.METADATA`.
     */
    suspend fun createEventIdempotent(
        callerId: String,
        toolName: String,
        idempotencyKey: String,
        canonicalArgsHash: String,
        title: String,
        description: String = "",
        startAtIso: String,
        endAtIso: String,
        timeZoneRaw: String,
        allowOverlap: Boolean = false
    ): IdempotentWriteResult {
        val cleanTitle = validateTitle(title)
        val cleanDesc = validateDescription(description)
        val zoneId = CalendarTimeUtils.parseIanaTimeZone(timeZoneRaw, "timeZone")
        val startInstant = CalendarTimeUtils.parseEventInstantForZone(startAtIso, zoneId, "startAt")
        val endInstant = CalendarTimeUtils.parseEventInstantForZone(endAtIso, zoneId, "endAt")
        CalendarTimeUtils.validateEventInterval(startInstant, endInstant)

        val normStart = CalendarTimeUtils.normalizeToSecondPrecision(startInstant)
        val normEnd = CalendarTimeUtils.normalizeToSecondPrecision(endInstant)
        val startMs = normStart.toEpochMilli()
        val endMs = normEnd.toEpochMilli()
        val normalizedStartIso = CalendarTimeUtils.formatIsoWithOffset(normStart, zoneId)
        val normalizedEndIso = CalendarTimeUtils.formatIsoWithOffset(normEnd, zoneId)

        return writeMutex.withLock {
            database.withTransaction {
                // 1. Idempotency lookup MUST run BEFORE conflict checks so same-key retries
                //    return the originally committed receipt even if later events now overlap.
                val existingIdem = idempotencyDao.find(callerId, toolName, idempotencyKey)
                if (existingIdem != null) {
                    if (existingIdem.requestHash == canonicalArgsHash) {
                        val savedOutput = AapCodec.json.parseToJsonElement(existingIdem.responseJson).jsonObject
                        return@withTransaction IdempotentWriteResult(output = savedOutput, replayed = true)
                    } else {
                        throw AapException(
                            errorType = AapErrorType.IDEMPOTENCY_CONFLICT,
                            message = "Idempotency key '$idempotencyKey' was already used with different arguments",
                            details = buildJsonObject { put("idempotencyKey", idempotencyKey) }
                        )
                    }
                }

                // 2. Transactional overlap detection (half-open interval [start, end))
                val conflicts = eventDao.findOverlapping(startMs, endMs, excludeEventId = null)
                val conflictsJson = buildConflictsMetadataArray(conflicts)

                if (conflicts.isNotEmpty() && !allowOverlap) {
                    // Phase 3.4 Section 2: Express time conflict as explicit BUSINESS_REJECTED
                    // (confirmed zero DB write) with privacy-safe METADATA conflict details only.
                    throw AapException(
                        errorType = AapErrorType.BUSINESS_REJECTED,
                        message = "Time conflict detected with ${conflicts.size} existing event(s); calendar event was NOT created.",
                        details = buildJsonObject {
                            put("reason", "TIME_CONFLICT")
                            put("writeCommitted", false)
                            put("conflict", true)
                            put("startAt", normalizedStartIso)
                            put("endAt", normalizedEndIso)
                            put("timeZone", zoneId.id)
                            put("conflicts", conflictsJson)
                        }
                    )
                }

                // 3. Atomic insert of event + idempotency receipt
                val nowMs = System.currentTimeMillis()
                val nowIso = CalendarTimeUtils.formatIsoWithOffset(Instant.ofEpochMilli(nowMs), zoneId)
                val entity = CalendarEventEntity(
                    eventId = UUID.randomUUID().toString(),
                    title = cleanTitle,
                    description = cleanDesc,
                    startEpochMs = startMs,
                    endEpochMs = endMs,
                    startAtIso = normalizedStartIso,
                    endAtIso = normalizedEndIso,
                    timeZone = zoneId.id,
                    createdAtEpochMs = nowMs,
                    createdAtIso = nowIso,
                    updatedAtEpochMs = nowMs,
                    updatedAtIso = nowIso,
                    revision = 1L
                )

                val output = buildJsonObject {
                    put("created", true)
                    put("eventId", entity.eventId)
                    put("revision", entity.revision)
                    put("startAt", entity.startAtIso)
                    put("endAt", entity.endAtIso)
                    put("timeZone", entity.timeZone)
                    put("conflict", conflicts.isNotEmpty())
                    put("conflicts", conflictsJson)
                }
                val outputJson = AapCodec.json.encodeToString(JsonObject.serializer(), output)

                eventDao.insert(entity)
                idempotencyDao.insert(
                    CalendarIdempotencyRecordEntity(
                        callerId = callerId,
                        toolName = toolName,
                        idempotencyKey = idempotencyKey,
                        requestHash = canonicalArgsHash,
                        responseJson = outputJson,
                        createdAtEpochMs = nowMs
                    )
                )
                IdempotentWriteResult(output = output, replayed = false)
            }
        }
    }

    /**
     * AAP `calendar.update` with idempotency-first lookup, optimistic `expectedRevision` lock,
     * and serialized transactional conflict detection (excluding self).
     */
    suspend fun updateEventIdempotent(
        callerId: String,
        toolName: String,
        idempotencyKey: String,
        canonicalArgsHash: String,
        eventId: String,
        expectedRevision: Long,
        title: String? = null,
        description: String? = null,
        startAtIso: String? = null,
        endAtIso: String? = null,
        timeZoneRaw: String? = null,
        allowOverlap: Boolean = false
    ): IdempotentWriteResult {
        val cleanId = validateEventId(eventId)
        if (expectedRevision < 1L) {
            throw AapException(AapErrorType.INVALID_ARGUMENTS, "expectedRevision must be >= 1")
        }
        if (title == null && description == null && startAtIso == null && endAtIso == null && timeZoneRaw == null) {
            throw AapException(
                AapErrorType.INVALID_ARGUMENTS,
                "At least one field (title, description, startAt, endAt, timeZone) must be provided for calendar.update"
            )
        }
        val validatedTitle = title?.let { validateTitle(it) }
        val validatedDesc = description?.let { validateDescription(it) }
        val validatedZoneOverride = timeZoneRaw?.let { CalendarTimeUtils.parseIanaTimeZone(it, "timeZone") }

        return writeMutex.withLock {
            database.withTransaction {
                // 1. Idempotency lookup MUST run BEFORE revision & conflict checks so replaying
                //    an already-committed update returns the saved receipt even though revision incremented!
                val existingIdem = idempotencyDao.find(callerId, toolName, idempotencyKey)
                if (existingIdem != null) {
                    if (existingIdem.requestHash == canonicalArgsHash) {
                        val savedOutput = AapCodec.json.parseToJsonElement(existingIdem.responseJson).jsonObject
                        return@withTransaction IdempotentWriteResult(output = savedOutput, replayed = true)
                    } else {
                        throw AapException(
                            errorType = AapErrorType.IDEMPOTENCY_CONFLICT,
                            message = "Idempotency key '$idempotencyKey' was already used with different arguments",
                            details = buildJsonObject { put("idempotencyKey", idempotencyKey) }
                        )
                    }
                }

                // 2. Load event & enforce optimistic concurrency revision check
                val existing = eventDao.getById(cleanId)
                    ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Calendar event not found for eventId='$cleanId'")

                if (existing.revision != expectedRevision) {
                    throw AapException(
                        errorType = AapErrorType.BUSINESS_REJECTED,
                        message = "Revision mismatch (expected $expectedRevision, current ${existing.revision}); calendar event was NOT updated.",
                        details = buildJsonObject {
                            put("reason", "REVISION_MISMATCH")
                            put("writeCommitted", false)
                            put("eventId", existing.eventId)
                            put("expectedRevision", expectedRevision)
                            put("currentRevision", existing.revision)
                        }
                    )
                }

                // 3. Resolve patched interval & validate (preserving exact existing timestamps when unchanged!)
                val targetZone = validatedZoneOverride ?: CalendarTimeUtils.parseIanaTimeZone(existing.timeZone, "timeZone")
                val targetStartInstant = if (startAtIso != null) {
                    CalendarTimeUtils.normalizeToSecondPrecision(
                        CalendarTimeUtils.parseEventInstantForZone(startAtIso, targetZone, "startAt")
                    )
                } else {
                    Instant.ofEpochMilli(existing.startEpochMs)
                }
                val targetEndInstant = if (endAtIso != null) {
                    CalendarTimeUtils.normalizeToSecondPrecision(
                        CalendarTimeUtils.parseEventInstantForZone(endAtIso, targetZone, "endAt")
                    )
                } else {
                    Instant.ofEpochMilli(existing.endEpochMs)
                }
                CalendarTimeUtils.validateEventInterval(targetStartInstant, targetEndInstant)

                val targetStartMs = targetStartInstant.toEpochMilli()
                val targetEndMs = targetEndInstant.toEpochMilli()
                val normalizedStartIso = CalendarTimeUtils.formatIsoWithOffset(targetStartInstant, targetZone)
                val normalizedEndIso = CalendarTimeUtils.formatIsoWithOffset(targetEndInstant, targetZone)
                val targetTitle = validatedTitle ?: existing.title
                val targetDesc = validatedDesc ?: existing.description

                // 4. Transactional overlap detection excluding self
                val conflicts = eventDao.findOverlapping(targetStartMs, targetEndMs, excludeEventId = existing.eventId)
                val conflictsJson = buildConflictsMetadataArray(conflicts)

                if (conflicts.isNotEmpty() && !allowOverlap) {
                    throw AapException(
                        errorType = AapErrorType.BUSINESS_REJECTED,
                        message = "Time conflict detected with ${conflicts.size} existing event(s); calendar event was NOT updated.",
                        details = buildJsonObject {
                            put("reason", "TIME_CONFLICT")
                            put("writeCommitted", false)
                            put("conflict", true)
                            put("eventId", existing.eventId)
                            put("currentRevision", existing.revision)
                            put("startAt", normalizedStartIso)
                            put("endAt", normalizedEndIso)
                            put("timeZone", targetZone.id)
                            put("conflicts", conflictsJson)
                        }
                    )
                }

                // 5. Conditional revision update + atomic idempotency record
                val nowMs = System.currentTimeMillis()
                val nowIso = CalendarTimeUtils.formatIsoWithOffset(Instant.ofEpochMilli(nowMs), targetZone)
                val newRevision = existing.revision + 1L

                val rows = eventDao.updateWithExpectedRevision(
                    eventId = existing.eventId,
                    expectedRevision = expectedRevision,
                    newRevision = newRevision,
                    title = targetTitle,
                    description = targetDesc,
                    startEpochMs = targetStartMs,
                    endEpochMs = targetEndMs,
                    startAtIso = normalizedStartIso,
                    endAtIso = normalizedEndIso,
                    timeZone = targetZone.id,
                    updatedAtEpochMs = nowMs,
                    updatedAtIso = nowIso
                )
                if (rows != 1) {
                    val latest = eventDao.getById(existing.eventId)
                    throw AapException(
                        errorType = AapErrorType.BUSINESS_REJECTED,
                        message = "Concurrent revision mismatch; calendar event was NOT updated.",
                        details = buildJsonObject {
                            put("reason", "REVISION_MISMATCH")
                            put("writeCommitted", false)
                            put("eventId", existing.eventId)
                            put("expectedRevision", expectedRevision)
                            put("currentRevision", latest?.revision ?: existing.revision)
                        }
                    )
                }

                val output = buildJsonObject {
                    put("updated", true)
                    put("eventId", existing.eventId)
                    put("revision", newRevision)
                    put("revisionMismatch", false)
                    put("startAt", normalizedStartIso)
                    put("endAt", normalizedEndIso)
                    put("timeZone", targetZone.id)
                    put("conflict", conflicts.isNotEmpty())
                    put("conflicts", conflictsJson)
                }
                val outputJson = AapCodec.json.encodeToString(JsonObject.serializer(), output)

                idempotencyDao.insert(
                    CalendarIdempotencyRecordEntity(
                        callerId = callerId,
                        toolName = toolName,
                        idempotencyKey = idempotencyKey,
                        requestHash = canonicalArgsHash,
                        responseJson = outputJson,
                        createdAtEpochMs = nowMs
                    )
                )
                IdempotentWriteResult(output = output, replayed = false)
            }
        }
    }

    suspend fun deleteEventManual(eventId: String): Boolean {
        val cleanId = eventId.trim()
        if (cleanId.isEmpty()) return false
        return writeMutex.withLock {
            database.withTransaction {
                eventDao.deleteById(cleanId) > 0
            }
        }
    }

    /**
     * Permanently deletes a single calendar event transactionally with persistent idempotency.
     * Rejects with [AapErrorType.BUSINESS_REJECTED] when the event does not exist (zero false success).
     */
    suspend fun deleteEventIdempotent(
        callerId: String,
        toolName: String,
        idempotencyKey: String,
        canonicalArgsHash: String,
        eventId: String
    ): IdempotentWriteResult {
        val cleanId = validateEventId(eventId)
        return writeMutex.withLock {
            database.withTransaction {
                val existingIdem = idempotencyDao.find(callerId, toolName, idempotencyKey)
                if (existingIdem != null) {
                    if (existingIdem.requestHash == canonicalArgsHash) {
                        val savedOutput = AapCodec.json.parseToJsonElement(existingIdem.responseJson).jsonObject
                        return@withTransaction IdempotentWriteResult(output = savedOutput, replayed = true)
                    } else {
                        throw AapException(
                            errorType = AapErrorType.IDEMPOTENCY_CONFLICT,
                            message = "Idempotency key '$idempotencyKey' was already used with different arguments",
                            details = buildJsonObject { put("idempotencyKey", idempotencyKey) }
                        )
                    }
                }

                val deletedRows = eventDao.deleteById(cleanId)
                if (deletedRows == 0) {
                    throw AapException(
                        errorType = AapErrorType.BUSINESS_REJECTED,
                        message = "Calendar event not found for eventId='$cleanId'",
                        details = buildJsonObject {
                            put("reason", "NOT_FOUND")
                            put("eventId", cleanId)
                            put("writeCommitted", false)
                        }
                    )
                }

                val nowMs = System.currentTimeMillis()
                val nowIso = CalendarTimeUtils.formatIsoWithOffset(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault())
                val output = buildJsonObject {
                    put("eventId", cleanId)
                    put("deleted", true)
                    put("deletedAt", nowIso)
                }
                val outputJson = AapCodec.json.encodeToString(JsonObject.serializer(), output)
                idempotencyDao.insert(
                    CalendarIdempotencyRecordEntity(
                        callerId = callerId,
                        toolName = toolName,
                        idempotencyKey = idempotencyKey,
                        requestHash = canonicalArgsHash,
                        responseJson = outputJson,
                        createdAtEpochMs = nowMs
                    )
                )
                IdempotentWriteResult(output = output, replayed = false)
            }
        }
    }

    private fun buildConflictsMetadataArray(conflicts: List<CalendarEventEntity>): JsonArray =
        JsonArray(
            conflicts.take(MAX_REPORTED_CONFLICTS).map { c ->
                buildJsonObject {
                    // Privacy-safe metadata ONLY (never echo private title/description into METADATA receipt!)
                    put("eventId", c.eventId)
                    put("startAt", c.startAtIso)
                    put("endAt", c.endAtIso)
                    put("timeZone", c.timeZone)
                }
            }
        )

    private fun validateEventId(eventId: String): String {
        val clean = eventId.trim()
        if (clean.isEmpty() || clean.length > 64) {
            throw AapException(AapErrorType.INVALID_ARGUMENTS, "eventId must be 1..64 non-blank characters")
        }
        return clean
    }

    private fun validateTitle(title: String): String {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) {
            throw AapException(AapErrorType.INVALID_ARGUMENTS, "Event title must not be blank")
        }
        if (trimmed.length > MAX_TITLE_LENGTH) {
            throw AapException(
                AapErrorType.INVALID_ARGUMENTS,
                "Event title exceeds max length of $MAX_TITLE_LENGTH characters"
            )
        }
        return trimmed
    }

    private fun validateDescription(description: String): String {
        if (description.length > MAX_DESCRIPTION_LENGTH) {
            throw AapException(
                AapErrorType.INVALID_ARGUMENTS,
                "Event description exceeds max length of $MAX_DESCRIPTION_LENGTH characters"
            )
        }
        return description
    }

    companion object {
        const val MAX_TITLE_LENGTH = 200
        const val MAX_DESCRIPTION_LENGTH = 4_000
        const val DEFAULT_LIST_LIMIT = 20
        const val MAX_LIST_LIMIT = 50
        const val MAX_LIST_OFFSET = 10_000
        const val MAX_REPORTED_CONFLICTS = 20
    }
}
