package com.paos.todo.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

data class TodoCounts(val total: Int, val pending: Int, val completed: Int)

@Dao
interface TodoDao {
    /**
     * Deterministic ordering across UI and Agent queries:
     * 1. pending before completed
     * 2. high > normal > low priority
     * 3. earliest non-null dueDate first (nulls last)
     * 4. newest createdAtEpochMs first
     * 5. todoId ASC tie-breaker
     */
    @Query(
        """
        SELECT * FROM todos
        ORDER BY
            CASE status WHEN 'pending' THEN 0 ELSE 1 END ASC,
            CASE priority WHEN 'high' THEN 0 WHEN 'normal' THEN 1 ELSE 2 END ASC,
            CASE WHEN dueDate IS NULL THEN 1 ELSE 0 END ASC,
            dueDate ASC,
            createdAtEpochMs DESC,
            todoId ASC
        """
    )
    fun observeAll(): Flow<List<TodoEntity>>

    @Query(
        """
        SELECT * FROM todos
        WHERE (:statusFilter = 'all' OR status = :statusFilter)
          AND (:priorityFilter IS NULL OR priority = :priorityFilter)
          AND (:dueDateFilter IS NULL OR dueDate = :dueDateFilter)
        ORDER BY
            CASE status WHEN 'pending' THEN 0 ELSE 1 END ASC,
            CASE priority WHEN 'high' THEN 0 WHEN 'normal' THEN 1 ELSE 2 END ASC,
            CASE WHEN dueDate IS NULL THEN 1 ELSE 0 END ASC,
            dueDate ASC,
            createdAtEpochMs DESC,
            todoId ASC
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun listFilteredPage(
        statusFilter: String,
        priorityFilter: String?,
        dueDateFilter: String?,
        limit: Int,
        offset: Int
    ): List<TodoEntity>

    @Query(
        """
        SELECT COUNT(CASE WHEN (:statusFilter = 'all' OR status = :statusFilter)
                          AND (:priorityFilter IS NULL OR priority = :priorityFilter)
                          AND (:dueDateFilter IS NULL OR dueDate = :dueDateFilter) THEN 1 END) AS total,
               COUNT(CASE WHEN status = 'pending' THEN 1 END) AS pending,
               COUNT(CASE WHEN status = 'completed' THEN 1 END) AS completed
        FROM todos
        """
    )
    suspend fun counts(statusFilter: String, priorityFilter: String?, dueDateFilter: String?): TodoCounts

    @Query("SELECT * FROM todos WHERE todoId = :todoId LIMIT 1")
    suspend fun getById(todoId: String): TodoEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(todo: TodoEntity)

    @Query(
        """
        UPDATE todos
        SET status = :status, updatedAtIso = :updatedAtIso, completedAtIso = :completedAtIso
        WHERE todoId = :todoId AND status != 'completed'
        """
    )
    suspend fun markCompleted(
        todoId: String,
        status: String,
        updatedAtIso: String,
        completedAtIso: String
    ): Int

    @Query("DELETE FROM todos WHERE todoId = :todoId")
    suspend fun deleteById(todoId: String): Int
}

@Dao
interface TodoIdempotencyDao {
    @Query(
        """
        SELECT * FROM idempotency_records
        WHERE callerId = :callerId AND toolName = :toolName AND idempotencyKey = :idempotencyKey
        LIMIT 1
        """
    )
    suspend fun find(
        callerId: String,
        toolName: String,
        idempotencyKey: String
    ): TodoIdempotencyRecordEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(record: TodoIdempotencyRecordEntity)
}
