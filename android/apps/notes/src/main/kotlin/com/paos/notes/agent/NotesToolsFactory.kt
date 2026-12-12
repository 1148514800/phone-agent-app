package com.paos.notes.agent

import com.paos.notes.BuildConfig
import com.paos.notes.data.NotesRepository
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

object NotesToolsFactory {
    const val APP_ID = "paos.notes"
    const val APP_NAME = "PAOS Notes"
    const val APP_VERSION = BuildConfig.VERSION_NAME

    const val PERM_READ = "notes.read"
    const val PERM_WRITE = "notes.write"
    const val PERM_DELETE = "notes.delete"

    fun createDispatcher(repository: NotesRepository): AapDispatcher {
        val createDescriptor = ToolDescriptor(
            name = "notes.create",
            description = "Create a new note in private storage with persistent idempotency.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("title"), JsonPrimitive("content"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("title", buildJsonObject {
                        put("type", "string")
                        put("minLength", 1)
                        put("maxLength", NotesRepository.MAX_TITLE_LENGTH)
                    })
                    put("content", buildJsonObject {
                        put("type", "string")
                        put("minLength", 0)
                        put("maxLength", NotesRepository.MAX_CONTENT_LENGTH)
                    })
                })
            },
            outputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("noteId"), JsonPrimitive("title"), JsonPrimitive("createdAt"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("noteId", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 64) })
                    put("title", buildJsonObject { put("type", "string") })
                    put("createdAt", buildJsonObject { put("type", "string") })
                })
            },
            requiredPermissions = listOf(PERM_WRITE),
            sideEffect = SideEffect.WRITE,
            idempotency = IdempotencySpec(required = true, scope = "caller_and_tool"),
            // Retains {noteId, title, createdAt} for AAP v0.1 conformance compatibility;
            // contains user-authored free-text title -> classified strictly as PRIVATE_CONTENT.
            outputDataClassification = DataClassification.PRIVATE_CONTENT
        )

        val listDescriptor = ToolDescriptor(
            name = "notes.list",
            description = "List bounded note summaries (ID, title, timestamp) without returning full content bodies.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("limit", buildJsonObject {
                        put("type", "integer")
                        put("minimum", 1)
                        put("maximum", NotesRepository.MAX_LIST_LIMIT)
                    })
                    put("offset", buildJsonObject {
                        put("type", "integer")
                        put("minimum", 0)
                        put("maximum", NotesRepository.MAX_LIST_OFFSET)
                    })
                })
            },
            outputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("items"), JsonPrimitive("totalCount"), JsonPrimitive("hasMore"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("items", buildJsonObject {
                        put("type", "array")
                        put("maxItems", NotesRepository.MAX_LIST_LIMIT)
                        put("items", buildJsonObject {
                            put("type", "object")
                            put(
                                "required",
                                JsonArray(
                                    listOf(
                                        JsonPrimitive("noteId"),
                                        JsonPrimitive("title"),
                                        JsonPrimitive("createdAt"),
                                        JsonPrimitive("contentLength")
                                    )
                                )
                            )
                            put("additionalProperties", false)
                            put("properties", buildJsonObject {
                                put("noteId", buildJsonObject { put("type", "string") })
                                put("title", buildJsonObject { put("type", "string") })
                                put("createdAt", buildJsonObject { put("type", "string") })
                                put("contentLength", buildJsonObject { put("type", "integer"); put("minimum", 0) })
                            })
                        })
                    })
                    put("totalCount", buildJsonObject { put("type", "integer"); put("minimum", 0) })
                    put("hasMore", buildJsonObject { put("type", "boolean") })
                    put("nextOffset", buildJsonObject {
                        put("type", JsonArray(listOf(JsonPrimitive("integer"), JsonPrimitive("null"))))
                    })
                })
            },
            requiredPermissions = listOf(PERM_READ),
            sideEffect = SideEffect.READ_ONLY,
            idempotency = IdempotencySpec(required = false, scope = "none"),
            // Returns user-authored free-text note titles -> classified strictly as PRIVATE_CONTENT.
            outputDataClassification = DataClassification.PRIVATE_CONTENT
        )

        val getDescriptor = ToolDescriptor(
            name = "notes.get",
            description = "Get full details of a single note by noteId.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("noteId"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("noteId", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 64) })
                })
            },
            outputSchema = buildJsonObject {
                put("type", "object")
                put(
                    "required",
                    JsonArray(
                        listOf(
                            JsonPrimitive("noteId"),
                            JsonPrimitive("title"),
                            JsonPrimitive("content"),
                            JsonPrimitive("createdAt"),
                            JsonPrimitive("updatedAt")
                        )
                    )
                )
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("noteId", buildJsonObject { put("type", "string") })
                    put("title", buildJsonObject { put("type", "string") })
                    put("content", buildJsonObject { put("type", "string") })
                    put("createdAt", buildJsonObject { put("type", "string") })
                    put("updatedAt", buildJsonObject { put("type", "string") })
                })
            },
            requiredPermissions = listOf(PERM_READ),
            sideEffect = SideEffect.READ_ONLY,
            idempotency = IdempotencySpec(required = false, scope = "none"),
            outputDataClassification = DataClassification.PRIVATE_CONTENT
        )

        val deleteDescriptor = ToolDescriptor(
            name = "notes.delete",
            description = "Permanently delete a single note by noteId.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("noteId"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("noteId", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 64) })
                })
            },
            outputSchema = buildJsonObject {
                put("type", "object")
                put(
                    "required",
                    JsonArray(listOf(JsonPrimitive("noteId"), JsonPrimitive("deleted"), JsonPrimitive("deletedAt")))
                )
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("noteId", buildJsonObject { put("type", "string") })
                    put("deleted", buildJsonObject { put("type", "boolean") })
                    put("deletedAt", buildJsonObject { put("type", "string") })
                })
            },
            requiredPermissions = listOf(PERM_DELETE),
            sideEffect = SideEffect.DESTRUCTIVE,
            idempotency = IdempotencySpec(required = true, scope = "caller+tool+key"),
            outputDataClassification = DataClassification.METADATA
        )

        return AgentAppRegistry.builder(APP_ID, APP_NAME, APP_VERSION)
            .registerTool(createDescriptor) { ctx ->
                val title = ctx.arguments.getValue("title").jsonPrimitive.content
                val content = ctx.arguments.getValue("content").jsonPrimitive.content
                val key = ctx.idempotencyKey
                    ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Missing idempotencyKey")
                val result = repository.createNoteIdempotent(
                    callerId = ctx.caller.callerId,
                    toolName = ctx.toolName,
                    idempotencyKey = key,
                    canonicalArgsHash = ctx.canonicalArgsHash,
                    title = title,
                    content = content
                )
                ToolExecutionOutcome(output = result.output, replayed = result.replayed)
            }
            .registerTool(listDescriptor) { ctx ->
                // Never silently fall back to defaults if a parameter was supplied;
                // defaults apply strictly when the optional key is absent.
                val limit = if ("limit" in ctx.arguments) {
                    AapJsonNumbers.requireStrictInt(ctx.arguments["limit"], "limit")
                } else {
                    NotesRepository.DEFAULT_LIST_LIMIT
                }
                val offset = if ("offset" in ctx.arguments) {
                    AapJsonNumbers.requireStrictInt(ctx.arguments["offset"], "offset")
                } else {
                    0
                }
                val page = repository.listNotes(limit = limit, offset = offset)
                val out = buildJsonObject {
                    put("items", JsonArray(page.items.map { note ->
                        buildJsonObject {
                            put("noteId", note.noteId)
                            put("title", note.title)
                            put("createdAt", note.createdAtIso)
                            put("contentLength", note.content.length)
                        }
                    }))
                    put("totalCount", page.totalCount)
                    put("hasMore", page.hasMore)
                    put("nextOffset", page.nextOffset?.let { JsonPrimitive(it) } ?: JsonNull)
                }
                ToolExecutionOutcome(output = out)
            }
            .registerTool(getDescriptor) { ctx ->
                val noteId = ctx.arguments.getValue("noteId").jsonPrimitive.content
                val note = repository.getNote(noteId)
                    ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Note not found for noteId='$noteId'")
                val out = buildJsonObject {
                    put("noteId", note.noteId)
                    put("title", note.title)
                    put("content", note.content)
                    put("createdAt", note.createdAtIso)
                    put("updatedAt", note.updatedAtIso)
                }
                ToolExecutionOutcome(output = out)
            }
            .registerTool(deleteDescriptor) { ctx ->
                val noteId = ctx.arguments.getValue("noteId").jsonPrimitive.content
                val key = ctx.idempotencyKey
                    ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Missing idempotencyKey")
                val result = repository.deleteNoteIdempotent(
                    callerId = ctx.caller.callerId,
                    toolName = ctx.toolName,
                    idempotencyKey = key,
                    canonicalArgsHash = ctx.canonicalArgsHash,
                    noteId = noteId
                )
                ToolExecutionOutcome(output = result.output, replayed = result.replayed)
            }
            .build()
            .toDispatcher()
    }
}
