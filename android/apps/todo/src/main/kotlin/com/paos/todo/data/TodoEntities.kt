package com.paos.todo.data

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapException
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

@Entity(tableName = "todos")
data class TodoEntity(
    @PrimaryKey val todoId: String,
    val title: String,
    val description: String,
    val status: String,
    val priority: String,
    val dueDate: String?,
    val createdAtEpochMs: Long,
    val createdAtIso: String,
    val updatedAtIso: String,
    val completedAtIso: String?
)

@Entity(
    tableName = "idempotency_records",
    primaryKeys = ["callerId", "toolName", "idempotencyKey"]
)
data class TodoIdempotencyRecordEntity(
    val callerId: String,
    val toolName: String,
    val idempotencyKey: String,
    val requestHash: String,
    val responseJson: String,
    val createdAtEpochMs: Long
)

object TodoValues {
    const val STATUS_PENDING = "pending"
    const val STATUS_COMPLETED = "completed"
    const val STATUS_ALL = "all"

    const val PRIORITY_LOW = "low"
    const val PRIORITY_NORMAL = "normal"
    const val PRIORITY_HIGH = "high"

    val VALID_STATUSES = setOf(STATUS_PENDING, STATUS_COMPLETED)
    val VALID_FILTER_STATUSES = setOf(STATUS_ALL, STATUS_PENDING, STATUS_COMPLETED)
    val VALID_PRIORITIES = setOf(PRIORITY_LOW, PRIORITY_NORMAL, PRIORITY_HIGH)

    private val STRICT_DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private val STRICT_DATE_FORMATTER = DateTimeFormatter.ofPattern("uuuu-MM-dd")
        .withResolverStyle(ResolverStyle.STRICT)

    /**
     * Validates optional YYYY-MM-DD local calendar date strictly (rejects e.g. 2026-02-30 or free text).
     */
    fun validateOptionalDueDate(raw: String?): String? {
        if (raw == null) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (!STRICT_DATE_REGEX.matches(trimmed)) {
            throw AapException(
                AapErrorType.INVALID_ARGUMENTS,
                "dueDate must be a valid YYYY-MM-DD calendar date (got '$trimmed')"
            )
        }
        try {
            LocalDate.parse(trimmed, STRICT_DATE_FORMATTER)
        } catch (_: Exception) {
            throw AapException(
                AapErrorType.INVALID_ARGUMENTS,
                "dueDate '$trimmed' is not a valid calendar date"
            )
        }
        return trimmed
    }

    fun validatePriority(raw: String?): String {
        val value = (raw ?: PRIORITY_NORMAL).trim().lowercase()
        if (value !in VALID_PRIORITIES) {
            throw AapException(
                AapErrorType.INVALID_ARGUMENTS,
                "priority must be one of low, normal, high (got '$value')"
            )
        }
        return value
    }

    fun validateFilterStatus(raw: String?): String {
        val value = (raw ?: STATUS_ALL).trim().lowercase()
        if (value !in VALID_FILTER_STATUSES) {
            throw AapException(
                AapErrorType.INVALID_ARGUMENTS,
                "status filter must be one of all, pending, completed (got '$value')"
            )
        }
        return value
    }
}
