package com.paos.todo.data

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

data class IdempotentWriteResult(
    val output: JsonObject,
    val replayed: Boolean
)

data class TodoPage(
    val items: List<TodoEntity>,
    val totalCount: Int,
    val pendingCount: Int,
    val completedCount: Int,
    val hasMore: Boolean,
    val nextOffset: Int?
)

/**
 * Shared business logic & Room data source used by BOTH:
 * 1. PAOS Todo Compose UI (manual standalone usage)
 * 2. TodoAgentService AAP tools (todo.create, todo.list, todo.get, todo.complete)
 */
class TodoRepository(private val database: TodoDatabase) {
    private val todoDao = database.todoDao()
    private val idempotencyDao = database.idempotencyDao()

    fun observeAllTodos(): Flow<List<TodoEntity>> = todoDao.observeAll()

    suspend fun createTodoManual(
        title: String,
        description: String = "",
        priority: String = TodoValues.PRIORITY_NORMAL,
        dueDate: String? = null
    ): TodoEntity {
        val cleanTitle = validateTitle(title)
        val cleanDesc = validateDescription(description)
        val validPriority = TodoValues.validatePriority(priority)
        val validDueDate = TodoValues.validateOptionalDueDate(dueDate)

        val nowMs = System.currentTimeMillis()
        val nowIso = formatLocalOffsetIso(nowMs)
        val todo = TodoEntity(
            todoId = UUID.randomUUID().toString(),
            title = cleanTitle,
            description = cleanDesc,
            status = TodoValues.STATUS_PENDING,
            priority = validPriority,
            dueDate = validDueDate,
            createdAtEpochMs = nowMs,
            createdAtIso = nowIso,
            updatedAtIso = nowIso,
            completedAtIso = null
        )
        todoDao.insert(todo)
        return todo
    }

    suspend fun completeTodoManual(todoId: String): TodoEntity = database.withTransaction {
        val existing = todoDao.getById(todoId)
            ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Todo not found for todoId='$todoId'")
        if (existing.status == TodoValues.STATUS_COMPLETED) {
            return@withTransaction existing
        }
        val nowIso = formatLocalOffsetIso(System.currentTimeMillis())
        val updatedRows = todoDao.markCompleted(
            todoId = existing.todoId,
            status = TodoValues.STATUS_COMPLETED,
            updatedAtIso = nowIso,
            completedAtIso = nowIso
        )
        if (updatedRows == 0) {
            return@withTransaction todoDao.getById(existing.todoId) ?: existing
        }
        existing.copy(
            status = TodoValues.STATUS_COMPLETED,
            updatedAtIso = nowIso,
            completedAtIso = nowIso
        )
    }

    /**
     * Executes idempotency lookup, todo creation, and idempotency record persistence
     * inside a SINGLE atomic Room database transaction.
     * Output returns minimal metadata receipt (todoId, status, priority, createdAt)
     * without needlessly echoing full free-text descriptions.
     */
    suspend fun createTodoIdempotent(
        callerId: String,
        toolName: String,
        idempotencyKey: String,
        canonicalArgsHash: String,
        title: String,
        description: String = "",
        priority: String = TodoValues.PRIORITY_NORMAL,
        dueDate: String? = null
    ): IdempotentWriteResult {
        val cleanTitle = validateTitle(title)
        val cleanDesc = validateDescription(description)
        val validPriority = TodoValues.validatePriority(priority)
        val validDueDate = TodoValues.validateOptionalDueDate(dueDate)

        return database.withTransaction {
            val existing = idempotencyDao.find(callerId, toolName, idempotencyKey)
            if (existing != null) {
                if (existing.requestHash == canonicalArgsHash) {
                    val savedOutput = AapCodec.json.parseToJsonElement(existing.responseJson).jsonObject
                    return@withTransaction IdempotentWriteResult(output = savedOutput, replayed = true)
                } else {
                    throw AapException(
                        errorType = AapErrorType.IDEMPOTENCY_CONFLICT,
                        message = "Idempotency key '$idempotencyKey' was already used with different arguments",
                        details = buildJsonObject { put("idempotencyKey", idempotencyKey) }
                    )
                }
            }

            val nowMs = System.currentTimeMillis()
            val nowIso = formatLocalOffsetIso(nowMs)
            val todo = TodoEntity(
                todoId = UUID.randomUUID().toString(),
                title = cleanTitle,
                description = cleanDesc,
                status = TodoValues.STATUS_PENDING,
                priority = validPriority,
                dueDate = validDueDate,
                createdAtEpochMs = nowMs,
                createdAtIso = nowIso,
                updatedAtIso = nowIso,
                completedAtIso = null
            )

            // Minimal receipt (no private free-text content echoed back unnecessarily)
            val output = buildJsonObject {
                put("todoId", todo.todoId)
                put("status", todo.status)
                put("priority", todo.priority)
                put("createdAt", todo.createdAtIso)
            }
            val outputJson = AapCodec.json.encodeToString(JsonObject.serializer(), output)

            todoDao.insert(todo)
            idempotencyDao.insert(
                TodoIdempotencyRecordEntity(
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

    /**
     * Marks a todo completed atomically with persistent idempotency.
     * Completing an already-completed todo returns current state with `alreadyCompleted = true`
     * without mutating timestamps or duplicating business side effects.
     */
    suspend fun completeTodoIdempotent(
        callerId: String,
        toolName: String,
        idempotencyKey: String,
        canonicalArgsHash: String,
        todoId: String
    ): IdempotentWriteResult {
        val cleanId = todoId.trim()
        if (cleanId.isEmpty() || cleanId.length > 64) {
            throw AapException(AapErrorType.INVALID_ARGUMENTS, "todoId must be 1..64 non-blank characters")
        }

        return database.withTransaction {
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

            val todo = todoDao.getById(cleanId)
                ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Todo not found for todoId='$cleanId'")

            val nowMs = System.currentTimeMillis()
            val nowIso = formatLocalOffsetIso(nowMs)

            val (alreadyCompleted, effectiveCompletedAt) = if (todo.status == TodoValues.STATUS_COMPLETED) {
                true to (todo.completedAtIso ?: todo.updatedAtIso)
            } else {
                val updatedRows = todoDao.markCompleted(
                    todoId = todo.todoId,
                    status = TodoValues.STATUS_COMPLETED,
                    updatedAtIso = nowIso,
                    completedAtIso = nowIso
                )
                if (updatedRows == 0) {
                    val refreshed = todoDao.getById(todo.todoId) ?: todo
                    true to (refreshed.completedAtIso ?: refreshed.updatedAtIso)
                } else {
                    false to nowIso
                }
            }

            val output = buildJsonObject {
                put("todoId", todo.todoId)
                put("status", TodoValues.STATUS_COMPLETED)
                put("alreadyCompleted", alreadyCompleted)
                put("completedAt", effectiveCompletedAt)
            }
            val outputJson = AapCodec.json.encodeToString(JsonObject.serializer(), output)

            idempotencyDao.insert(
                TodoIdempotencyRecordEntity(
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

    suspend fun listTodos(
        status: String = TodoValues.STATUS_ALL,
        priority: String? = null,
        dueDate: String? = null,
        limit: Int = DEFAULT_LIST_LIMIT,
        offset: Int = 0
    ): TodoPage {
        val validStatus = TodoValues.validateFilterStatus(status)
        val validPriority = priority?.let { TodoValues.validatePriority(it) }
        val validDueDate = TodoValues.validateOptionalDueDate(dueDate)
        val boundedLimit = limit.coerceIn(1, MAX_LIST_LIMIT)
        val boundedOffset = offset.coerceIn(0, MAX_LIST_OFFSET)

        val total = todoDao.countFiltered(validStatus, validPriority, validDueDate)
        val pendingCount = todoDao.countPending()
        val completedCount = todoDao.countCompleted()
        val items = todoDao.listFilteredPage(validStatus, validPriority, validDueDate, boundedLimit, boundedOffset)
        val hasMore = boundedOffset + items.size < total
        return TodoPage(
            items = items,
            totalCount = total,
            pendingCount = pendingCount,
            completedCount = completedCount,
            hasMore = hasMore,
            nextOffset = if (hasMore) boundedOffset + items.size else null
        )
    }

    suspend fun getTodo(todoId: String): TodoEntity? = todoDao.getById(todoId)

    suspend fun deleteTodoManual(todoId: String): Boolean {
        val cleanId = todoId.trim()
        if (cleanId.isEmpty()) return false
        return todoDao.deleteById(cleanId) > 0
    }

    /**
     * Permanently deletes a single todo transactionally with persistent idempotency.
     * Rejects with [AapErrorType.BUSINESS_REJECTED] when the todo does not exist (zero false success).
     */
    suspend fun deleteTodoIdempotent(
        callerId: String,
        toolName: String,
        idempotencyKey: String,
        canonicalArgsHash: String,
        todoId: String
    ): IdempotentWriteResult {
        val cleanId = todoId.trim()
        if (cleanId.isEmpty() || cleanId.length > 64) {
            throw AapException(AapErrorType.INVALID_ARGUMENTS, "todoId must be 1..64 non-blank characters")
        }
        return database.withTransaction {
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

            val deletedRows = todoDao.deleteById(cleanId)
            if (deletedRows == 0) {
                throw AapException(
                    errorType = AapErrorType.BUSINESS_REJECTED,
                    message = "Todo not found for todoId='$cleanId'",
                    details = buildJsonObject {
                        put("reason", "NOT_FOUND")
                        put("todoId", cleanId)
                        put("mutated", false)
                    }
                )
            }

            val nowMs = System.currentTimeMillis()
            val nowIso = formatLocalOffsetIso(nowMs)
            val output = buildJsonObject {
                put("todoId", cleanId)
                put("deleted", true)
                put("deletedAt", nowIso)
            }
            val outputJson = AapCodec.json.encodeToString(JsonObject.serializer(), output)
            idempotencyDao.insert(
                TodoIdempotencyRecordEntity(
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

    private fun formatLocalOffsetIso(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs)
            .atZone(ZoneId.systemDefault())
            .withNano(0)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    private fun validateTitle(title: String): String {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) {
            throw AapException(AapErrorType.INVALID_ARGUMENTS, "Todo title must not be blank")
        }
        if (trimmed.length > MAX_TITLE_LENGTH) {
            throw AapException(AapErrorType.INVALID_ARGUMENTS, "Todo title exceeds max length of $MAX_TITLE_LENGTH characters")
        }
        return trimmed
    }

    private fun validateDescription(description: String): String {
        if (description.length > MAX_DESCRIPTION_LENGTH) {
            throw AapException(
                AapErrorType.INVALID_ARGUMENTS,
                "Todo description exceeds max length of $MAX_DESCRIPTION_LENGTH characters"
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
    }
}
