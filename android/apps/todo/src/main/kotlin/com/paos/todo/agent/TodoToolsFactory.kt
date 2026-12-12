package com.paos.todo.agent

import com.paos.protocol.AapDispatcher
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapException
import com.paos.protocol.AapJsonNumbers
import com.paos.protocol.DataClassification
import com.paos.protocol.IdempotencySpec
import com.paos.protocol.SideEffect
import com.paos.protocol.ToolDescriptor
import com.paos.protocol.ToolExecutionOutcome
import com.paos.sdk.AgentAppRegistry
import com.paos.todo.BuildConfig
import com.paos.todo.data.TodoRepository
import com.paos.todo.data.TodoValues
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

object TodoToolsFactory {
    const val APP_ID = "paos.todo"
    const val APP_NAME = "PAOS Todo"
    const val APP_VERSION = BuildConfig.VERSION_NAME

    const val PERM_READ = "todo.read"
    const val PERM_WRITE = "todo.write"
    const val PERM_DELETE = "todo.delete"

    private val PRIORITY_ENUM = JsonArray(
        listOf(
            JsonPrimitive(TodoValues.PRIORITY_LOW),
            JsonPrimitive(TodoValues.PRIORITY_NORMAL),
            JsonPrimitive(TodoValues.PRIORITY_HIGH)
        )
    )
    private val STATUS_FILTER_ENUM = JsonArray(
        listOf(
            JsonPrimitive(TodoValues.STATUS_ALL),
            JsonPrimitive(TodoValues.STATUS_PENDING),
            JsonPrimitive(TodoValues.STATUS_COMPLETED)
        )
    )
    private val STATUS_ENUM = JsonArray(
        listOf(
            JsonPrimitive(TodoValues.STATUS_PENDING),
            JsonPrimitive(TodoValues.STATUS_COMPLETED)
        )
    )
    private const val DATE_PATTERN = "^\\d{4}-\\d{2}-\\d{2}$"

    fun createDispatcher(repository: TodoRepository): AapDispatcher {
        val createDescriptor = ToolDescriptor(
            name = "todo.create",
            description = "Create a new todo task with optional description, priority (low/normal/high), and YYYY-MM-DD dueDate. Uses persistent idempotency.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("title"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("title", buildJsonObject {
                        put("type", "string")
                        put("minLength", 1)
                        put("maxLength", TodoRepository.MAX_TITLE_LENGTH)
                    })
                    put("description", buildJsonObject {
                        put("type", "string")
                        put("minLength", 0)
                        put("maxLength", TodoRepository.MAX_DESCRIPTION_LENGTH)
                    })
                    put("priority", buildJsonObject {
                        put("type", "string")
                        put("enum", PRIORITY_ENUM)
                    })
                    put("dueDate", buildJsonObject {
                        put("type", "string")
                        put("pattern", DATE_PATTERN)
                    })
                })
            },
            outputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("todoId"), JsonPrimitive("status"), JsonPrimitive("priority"), JsonPrimitive("createdAt"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("todoId", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 64) })
                    put("status", buildJsonObject { put("type", "string"); put("enum", STATUS_ENUM) })
                    put("priority", buildJsonObject { put("type", "string"); put("enum", PRIORITY_ENUM) })
                    put("createdAt", buildJsonObject { put("type", "string") })
                })
            },
            requiredPermissions = listOf(PERM_WRITE),
            sideEffect = SideEffect.WRITE,
            idempotency = IdempotencySpec(required = true, scope = "caller_and_tool"),
            // Minimal receipt (ID, status, priority, timestamp — zero private title/description text)
            outputDataClassification = DataClassification.METADATA
        )

        val listDescriptor = ToolDescriptor(
            name = "todo.list",
            description = "Query todo tasks with optional status (all/pending/completed), priority, YYYY-MM-DD dueDate filters and pagination.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("status", buildJsonObject {
                        put("type", "string")
                        put("enum", STATUS_FILTER_ENUM)
                    })
                    put("priority", buildJsonObject {
                        put("type", "string")
                        put("enum", PRIORITY_ENUM)
                    })
                    put("dueDate", buildJsonObject {
                        put("type", "string")
                        put("pattern", DATE_PATTERN)
                    })
                    put("limit", buildJsonObject {
                        put("type", "integer")
                        put("minimum", 1)
                        put("maximum", TodoRepository.MAX_LIST_LIMIT)
                    })
                    put("offset", buildJsonObject {
                        put("type", "integer")
                        put("minimum", 0)
                        put("maximum", TodoRepository.MAX_LIST_OFFSET)
                    })
                })
            },
            outputSchema = buildJsonObject {
                put("type", "object")
                put(
                    "required",
                    JsonArray(
                        listOf(
                            JsonPrimitive("items"),
                            JsonPrimitive("totalCount"),
                            JsonPrimitive("pendingCount"),
                            JsonPrimitive("completedCount"),
                            JsonPrimitive("hasMore")
                        )
                    )
                )
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("items", buildJsonObject {
                        put("type", "array")
                        put("maxItems", TodoRepository.MAX_LIST_LIMIT)
                        put("items", buildJsonObject {
                            put("type", "object")
                            put(
                                "required",
                                JsonArray(
                                    listOf(
                                        JsonPrimitive("todoId"),
                                        JsonPrimitive("title"),
                                        JsonPrimitive("status"),
                                        JsonPrimitive("priority"),
                                        JsonPrimitive("createdAt")
                                    )
                                )
                            )
                            put("additionalProperties", false)
                            put("properties", buildJsonObject {
                                put("todoId", buildJsonObject { put("type", "string") })
                                put("title", buildJsonObject { put("type", "string") })
                                put("status", buildJsonObject { put("type", "string"); put("enum", STATUS_ENUM) })
                                put("priority", buildJsonObject { put("type", "string"); put("enum", PRIORITY_ENUM) })
                                put("dueDate", buildJsonObject { put("type", JsonArray(listOf(JsonPrimitive("string"), JsonPrimitive("null")))) })
                                put("createdAt", buildJsonObject { put("type", "string") })
                                put("completedAt", buildJsonObject { put("type", JsonArray(listOf(JsonPrimitive("string"), JsonPrimitive("null")))) })
                            })
                        })
                    })
                    put("totalCount", buildJsonObject { put("type", "integer"); put("minimum", 0) })
                    put("pendingCount", buildJsonObject { put("type", "integer"); put("minimum", 0) })
                    put("completedCount", buildJsonObject { put("type", "integer"); put("minimum", 0) })
                    put("hasMore", buildJsonObject { put("type", "boolean") })
                    put("nextOffset", buildJsonObject { put("type", JsonArray(listOf(JsonPrimitive("integer"), JsonPrimitive("null")))) })
                })
            },
            requiredPermissions = listOf(PERM_READ),
            sideEffect = SideEffect.READ_ONLY,
            idempotency = IdempotencySpec(required = false, scope = "none"),
            // Contains user-authored free-text titles -> classified strictly as PRIVATE_CONTENT!
            outputDataClassification = DataClassification.PRIVATE_CONTENT
        )

        val getDescriptor = ToolDescriptor(
            name = "todo.get",
            description = "Get full details of a single todo task by todoId.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("todoId"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("todoId", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 64) })
                })
            },
            outputSchema = buildJsonObject {
                put("type", "object")
                put(
                    "required",
                    JsonArray(
                        listOf(
                            JsonPrimitive("todoId"),
                            JsonPrimitive("title"),
                            JsonPrimitive("description"),
                            JsonPrimitive("status"),
                            JsonPrimitive("priority"),
                            JsonPrimitive("createdAt"),
                            JsonPrimitive("updatedAt")
                        )
                    )
                )
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("todoId", buildJsonObject { put("type", "string") })
                    put("title", buildJsonObject { put("type", "string") })
                    put("description", buildJsonObject { put("type", "string") })
                    put("status", buildJsonObject { put("type", "string"); put("enum", STATUS_ENUM) })
                    put("priority", buildJsonObject { put("type", "string"); put("enum", PRIORITY_ENUM) })
                    put("dueDate", buildJsonObject { put("type", JsonArray(listOf(JsonPrimitive("string"), JsonPrimitive("null")))) })
                    put("createdAt", buildJsonObject { put("type", "string") })
                    put("updatedAt", buildJsonObject { put("type", "string") })
                    put("completedAt", buildJsonObject { put("type", JsonArray(listOf(JsonPrimitive("string"), JsonPrimitive("null")))) })
                })
            },
            requiredPermissions = listOf(PERM_READ),
            sideEffect = SideEffect.READ_ONLY,
            idempotency = IdempotencySpec(required = false, scope = "none"),
            outputDataClassification = DataClassification.PRIVATE_CONTENT
        )

        val completeDescriptor = ToolDescriptor(
            name = "todo.complete",
            description = "Mark a todo task as completed by todoId with persistent idempotency.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("todoId"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("todoId", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 64) })
                })
            },
            outputSchema = buildJsonObject {
                put("type", "object")
                put(
                    "required",
                    JsonArray(
                        listOf(
                            JsonPrimitive("todoId"),
                            JsonPrimitive("status"),
                            JsonPrimitive("alreadyCompleted"),
                            JsonPrimitive("completedAt")
                        )
                    )
                )
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("todoId", buildJsonObject { put("type", "string") })
                    put("status", buildJsonObject { put("type", "string"); put("enum", STATUS_ENUM) })
                    put("alreadyCompleted", buildJsonObject { put("type", "boolean") })
                    put("completedAt", buildJsonObject { put("type", "string") })
                })
            },
            requiredPermissions = listOf(PERM_WRITE),
            sideEffect = SideEffect.WRITE,
            idempotency = IdempotencySpec(required = true, scope = "caller_and_tool"),
            // Minimal receipt (ID, status, alreadyCompleted, completedAt — zero private text)
            outputDataClassification = DataClassification.METADATA
        )

        val deleteDescriptor = ToolDescriptor(
            name = "todo.delete",
            description = "Permanently delete a single todo task by todoId with persistent idempotency.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("todoId"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("todoId", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 64) })
                })
            },
            outputSchema = buildJsonObject {
                put("type", "object")
                put(
                    "required",
                    JsonArray(listOf(JsonPrimitive("todoId"), JsonPrimitive("deleted"), JsonPrimitive("deletedAt")))
                )
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("todoId", buildJsonObject { put("type", "string") })
                    put("deleted", buildJsonObject { put("type", "boolean") })
                    put("deletedAt", buildJsonObject { put("type", "string") })
                })
            },
            requiredPermissions = listOf(PERM_DELETE),
            sideEffect = SideEffect.DESTRUCTIVE,
            idempotency = IdempotencySpec(required = true, scope = "caller_and_tool"),
            outputDataClassification = DataClassification.METADATA
        )

        return AgentAppRegistry.builder(APP_ID, APP_NAME, APP_VERSION)
            .registerTool(createDescriptor) { ctx ->
                val title = ctx.arguments.getValue("title").jsonPrimitive.content
                val description = ctx.arguments["description"]?.jsonPrimitive?.content ?: ""
                val priority = ctx.arguments["priority"]?.jsonPrimitive?.content ?: TodoValues.PRIORITY_NORMAL
                val dueDate = ctx.arguments["dueDate"]?.jsonPrimitive?.content
                val key = ctx.idempotencyKey
                    ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Missing idempotencyKey")
                val result = repository.createTodoIdempotent(
                    callerId = ctx.caller.callerId,
                    toolName = ctx.toolName,
                    idempotencyKey = key,
                    canonicalArgsHash = ctx.canonicalArgsHash,
                    title = title,
                    description = description,
                    priority = priority,
                    dueDate = dueDate
                )
                ToolExecutionOutcome(output = result.output, replayed = result.replayed)
            }
            .registerTool(listDescriptor) { ctx ->
                val status = ctx.arguments["status"]?.jsonPrimitive?.content ?: TodoValues.STATUS_ALL
                val priority = ctx.arguments["priority"]?.jsonPrimitive?.content
                val dueDate = ctx.arguments["dueDate"]?.jsonPrimitive?.content
                val limit = if ("limit" in ctx.arguments) {
                    AapJsonNumbers.requireStrictInt(ctx.arguments["limit"], "limit")
                } else {
                    TodoRepository.DEFAULT_LIST_LIMIT
                }
                val offset = if ("offset" in ctx.arguments) {
                    AapJsonNumbers.requireStrictInt(ctx.arguments["offset"], "offset")
                } else {
                    0
                }
                val page = repository.listTodos(
                    status = status,
                    priority = priority,
                    dueDate = dueDate,
                    limit = limit,
                    offset = offset
                )
                val out = buildJsonObject {
                    put("items", JsonArray(page.items.map { item ->
                        buildJsonObject {
                            put("todoId", item.todoId)
                            put("title", item.title)
                            put("status", item.status)
                            put("priority", item.priority)
                            put("dueDate", item.dueDate?.let { JsonPrimitive(it) } ?: JsonNull)
                            put("createdAt", item.createdAtIso)
                            put("completedAt", item.completedAtIso?.let { JsonPrimitive(it) } ?: JsonNull)
                        }
                    }))
                    put("totalCount", page.totalCount)
                    put("pendingCount", page.pendingCount)
                    put("completedCount", page.completedCount)
                    put("hasMore", page.hasMore)
                    put("nextOffset", page.nextOffset?.let { JsonPrimitive(it) } ?: JsonNull)
                }
                ToolExecutionOutcome(output = out)
            }
            .registerTool(getDescriptor) { ctx ->
                val todoId = ctx.arguments.getValue("todoId").jsonPrimitive.content
                val todo = repository.getTodo(todoId)
                    ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Todo not found for todoId='$todoId'")
                val out = buildJsonObject {
                    put("todoId", todo.todoId)
                    put("title", todo.title)
                    put("description", todo.description)
                    put("status", todo.status)
                    put("priority", todo.priority)
                    put("dueDate", todo.dueDate?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("createdAt", todo.createdAtIso)
                    put("updatedAt", todo.updatedAtIso)
                    put("completedAt", todo.completedAtIso?.let { JsonPrimitive(it) } ?: JsonNull)
                }
                ToolExecutionOutcome(output = out)
            }
            .registerTool(completeDescriptor) { ctx ->
                val todoId = ctx.arguments.getValue("todoId").jsonPrimitive.content
                val key = ctx.idempotencyKey
                    ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Missing idempotencyKey")
                val result = repository.completeTodoIdempotent(
                    callerId = ctx.caller.callerId,
                    toolName = ctx.toolName,
                    idempotencyKey = key,
                    canonicalArgsHash = ctx.canonicalArgsHash,
                    todoId = todoId
                )
                ToolExecutionOutcome(output = result.output, replayed = result.replayed)
            }
            .registerTool(deleteDescriptor) { ctx ->
                val todoId = ctx.arguments.getValue("todoId").jsonPrimitive.content
                val key = ctx.idempotencyKey
                    ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Missing idempotencyKey")
                val result = repository.deleteTodoIdempotent(
                    callerId = ctx.caller.callerId,
                    toolName = ctx.toolName,
                    idempotencyKey = key,
                    canonicalArgsHash = ctx.canonicalArgsHash,
                    todoId = todoId
                )
                ToolExecutionOutcome(output = result.output, replayed = result.replayed)
            }
            .build()
            .toDispatcher()
    }
}
