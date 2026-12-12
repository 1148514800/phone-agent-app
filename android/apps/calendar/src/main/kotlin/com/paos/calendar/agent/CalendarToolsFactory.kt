package com.paos.calendar.agent

import com.paos.calendar.BuildConfig
import com.paos.calendar.data.CalendarRepository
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

object CalendarToolsFactory {
    const val APP_ID = "paos.calendar"
    const val APP_NAME = "PAOS Calendar"
    const val APP_VERSION = BuildConfig.VERSION_NAME

    const val PERM_READ = "calendar.read"
    const val PERM_WRITE = "calendar.write"
    const val PERM_DELETE = "calendar.delete"

    private fun conflictItemSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        put(
            "required",
            JsonArray(
                listOf(
                    JsonPrimitive("eventId"),
                    JsonPrimitive("startAt"),
                    JsonPrimitive("endAt"),
                    JsonPrimitive("timeZone")
                )
            )
        )
        put("additionalProperties", false)
        put("properties", buildJsonObject {
            put("eventId", buildJsonObject { put("type", "string") })
            put("startAt", buildJsonObject { put("type", "string") })
            put("endAt", buildJsonObject { put("type", "string") })
            put("timeZone", buildJsonObject { put("type", "string") })
        })
    }

    fun createDispatcher(repository: CalendarRepository): AapDispatcher {
        val listDescriptor = ToolDescriptor(
            name = "calendar.list",
            description = "List calendar events overlapping a bounded half-open [rangeStart, rangeEnd) ISO-8601 time range (with explicit UTC offsets, max 93 days). Sorted deterministically by startAt, endAt, eventId.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("rangeStart"), JsonPrimitive("rangeEnd"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("rangeStart", buildJsonObject { put("type", "string"); put("minLength", 10); put("maxLength", 64) })
                    put("rangeEnd", buildJsonObject { put("type", "string"); put("minLength", 10); put("maxLength", 64) })
                    put("limit", buildJsonObject {
                        put("type", "integer")
                        put("minimum", 1)
                        put("maximum", CalendarRepository.MAX_LIST_LIMIT)
                    })
                    put("offset", buildJsonObject {
                        put("type", "integer")
                        put("minimum", 0)
                        put("maximum", CalendarRepository.MAX_LIST_OFFSET)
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
                            JsonPrimitive("hasMore")
                        )
                    )
                )
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("items", buildJsonObject {
                        put("type", "array")
                        put("maxItems", CalendarRepository.MAX_LIST_LIMIT)
                        put("items", buildJsonObject {
                            put("type", "object")
                            put(
                                "required",
                                JsonArray(
                                    listOf(
                                        JsonPrimitive("eventId"),
                                        JsonPrimitive("title"),
                                        JsonPrimitive("startAt"),
                                        JsonPrimitive("endAt"),
                                        JsonPrimitive("timeZone"),
                                        JsonPrimitive("revision"),
                                        JsonPrimitive("updatedAt")
                                    )
                                )
                            )
                            put("additionalProperties", false)
                            put("properties", buildJsonObject {
                                put("eventId", buildJsonObject { put("type", "string") })
                                put("title", buildJsonObject { put("type", "string") })
                                put("startAt", buildJsonObject { put("type", "string") })
                                put("endAt", buildJsonObject { put("type", "string") })
                                put("timeZone", buildJsonObject { put("type", "string") })
                                put("revision", buildJsonObject { put("type", "integer"); put("minimum", 1) })
                                put("updatedAt", buildJsonObject { put("type", "string") })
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
            outputDataClassification = DataClassification.PRIVATE_CONTENT
        )

        val getDescriptor = ToolDescriptor(
            name = "calendar.get",
            description = "Get full details of a single calendar event by eventId.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("eventId"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("eventId", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 64) })
                })
            },
            outputSchema = buildJsonObject {
                put("type", "object")
                put(
                    "required",
                    JsonArray(
                        listOf(
                            JsonPrimitive("eventId"),
                            JsonPrimitive("title"),
                            JsonPrimitive("description"),
                            JsonPrimitive("startAt"),
                            JsonPrimitive("endAt"),
                            JsonPrimitive("timeZone"),
                            JsonPrimitive("createdAt"),
                            JsonPrimitive("updatedAt"),
                            JsonPrimitive("revision")
                        )
                    )
                )
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("eventId", buildJsonObject { put("type", "string") })
                    put("title", buildJsonObject { put("type", "string") })
                    put("description", buildJsonObject { put("type", "string") })
                    put("startAt", buildJsonObject { put("type", "string") })
                    put("endAt", buildJsonObject { put("type", "string") })
                    put("timeZone", buildJsonObject { put("type", "string") })
                    put("createdAt", buildJsonObject { put("type", "string") })
                    put("updatedAt", buildJsonObject { put("type", "string") })
                    put("revision", buildJsonObject { put("type", "integer"); put("minimum", 1) })
                })
            },
            requiredPermissions = listOf(PERM_READ),
            sideEffect = SideEffect.READ_ONLY,
            idempotency = IdempotencySpec(required = false, scope = "none"),
            outputDataClassification = DataClassification.PRIVATE_CONTENT
        )

        val createDescriptor = ToolDescriptor(
            name = "calendar.create",
            description = "Create a single calendar event with explicit ISO-8601 startAt/endAt (including UTC offset) and IANA timeZone. Checks time conflicts transactionally; when allowOverlap=false (default), conflicts prevent creation and return structured conflict metadata.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put(
                    "required",
                    JsonArray(
                        listOf(
                            JsonPrimitive("title"),
                            JsonPrimitive("startAt"),
                            JsonPrimitive("endAt"),
                            JsonPrimitive("timeZone")
                        )
                    )
                )
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("title", buildJsonObject {
                        put("type", "string")
                        put("minLength", 1)
                        put("maxLength", CalendarRepository.MAX_TITLE_LENGTH)
                    })
                    put("description", buildJsonObject {
                        put("type", "string")
                        put("minLength", 0)
                        put("maxLength", CalendarRepository.MAX_DESCRIPTION_LENGTH)
                    })
                    put("startAt", buildJsonObject { put("type", "string"); put("minLength", 10); put("maxLength", 64) })
                    put("endAt", buildJsonObject { put("type", "string"); put("minLength", 10); put("maxLength", 64) })
                    put("timeZone", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 64) })
                    put("allowOverlap", buildJsonObject { put("type", "boolean") })
                })
            },
            outputSchema = buildJsonObject {
                put("type", "object")
                put(
                    "required",
                    JsonArray(
                        listOf(
                            JsonPrimitive("created"),
                            JsonPrimitive("eventId"),
                            JsonPrimitive("revision"),
                            JsonPrimitive("startAt"),
                            JsonPrimitive("endAt"),
                            JsonPrimitive("timeZone"),
                            JsonPrimitive("conflict"),
                            JsonPrimitive("conflicts")
                        )
                    )
                )
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("created", buildJsonObject { put("type", "boolean") })
                    put("eventId", buildJsonObject {
                        put("type", JsonArray(listOf(JsonPrimitive("string"), JsonPrimitive("null"))))
                    })
                    put("revision", buildJsonObject {
                        put("type", JsonArray(listOf(JsonPrimitive("integer"), JsonPrimitive("null"))))
                    })
                    put("startAt", buildJsonObject { put("type", "string") })
                    put("endAt", buildJsonObject { put("type", "string") })
                    put("timeZone", buildJsonObject { put("type", "string") })
                    put("conflict", buildJsonObject { put("type", "boolean") })
                    put("conflicts", buildJsonObject {
                        put("type", "array")
                        put("maxItems", CalendarRepository.MAX_REPORTED_CONFLICTS)
                        put("items", conflictItemSchema())
                    })
                })
            },
            requiredPermissions = listOf(PERM_WRITE),
            sideEffect = SideEffect.WRITE,
            idempotency = IdempotencySpec(required = true, scope = "caller_and_tool"),
            // Privacy-safe minimal receipt: zero private title/description echoed in output or conflict entries
            outputDataClassification = DataClassification.METADATA
        )

        val updateDescriptor = ToolDescriptor(
            name = "calendar.update",
            description = "Update an existing calendar event using optimistic concurrency (expectedRevision) and transactional conflict detection (excluding self). Uses persistent idempotency.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("eventId"), JsonPrimitive("expectedRevision"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("eventId", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 64) })
                    put("expectedRevision", buildJsonObject { put("type", "integer"); put("minimum", 1) })
                    put("title", buildJsonObject {
                        put("type", "string")
                        put("minLength", 1)
                        put("maxLength", CalendarRepository.MAX_TITLE_LENGTH)
                    })
                    put("description", buildJsonObject {
                        put("type", "string")
                        put("minLength", 0)
                        put("maxLength", CalendarRepository.MAX_DESCRIPTION_LENGTH)
                    })
                    put("startAt", buildJsonObject { put("type", "string"); put("minLength", 10); put("maxLength", 64) })
                    put("endAt", buildJsonObject { put("type", "string"); put("minLength", 10); put("maxLength", 64) })
                    put("timeZone", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 64) })
                    put("allowOverlap", buildJsonObject { put("type", "boolean") })
                })
            },
            outputSchema = buildJsonObject {
                put("type", "object")
                put(
                    "required",
                    JsonArray(
                        listOf(
                            JsonPrimitive("updated"),
                            JsonPrimitive("eventId"),
                            JsonPrimitive("revision"),
                            JsonPrimitive("revisionMismatch"),
                            JsonPrimitive("startAt"),
                            JsonPrimitive("endAt"),
                            JsonPrimitive("timeZone"),
                            JsonPrimitive("conflict"),
                            JsonPrimitive("conflicts")
                        )
                    )
                )
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("updated", buildJsonObject { put("type", "boolean") })
                    put("eventId", buildJsonObject { put("type", "string") })
                    put("revision", buildJsonObject { put("type", "integer"); put("minimum", 1) })
                    put("revisionMismatch", buildJsonObject { put("type", "boolean") })
                    put("startAt", buildJsonObject { put("type", "string") })
                    put("endAt", buildJsonObject { put("type", "string") })
                    put("timeZone", buildJsonObject { put("type", "string") })
                    put("conflict", buildJsonObject { put("type", "boolean") })
                    put("conflicts", buildJsonObject {
                        put("type", "array")
                        put("maxItems", CalendarRepository.MAX_REPORTED_CONFLICTS)
                        put("items", conflictItemSchema())
                    })
                })
            },
            requiredPermissions = listOf(PERM_WRITE),
            sideEffect = SideEffect.WRITE,
            idempotency = IdempotencySpec(required = true, scope = "caller_and_tool"),
            // Privacy-safe minimal receipt: zero private title/description echoed in output or conflict entries
            outputDataClassification = DataClassification.METADATA
        )

        val deleteDescriptor = ToolDescriptor(
            name = "calendar.delete",
            description = "Permanently delete a single calendar event by eventId with persistent idempotency.",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("eventId"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("eventId", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 64) })
                })
            },
            outputSchema = buildJsonObject {
                put("type", "object")
                put(
                    "required",
                    JsonArray(listOf(JsonPrimitive("eventId"), JsonPrimitive("deleted"), JsonPrimitive("deletedAt")))
                )
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("eventId", buildJsonObject { put("type", "string") })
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
            .registerTool(listDescriptor) { ctx ->
                val rangeStart = ctx.arguments.getValue("rangeStart").jsonPrimitive.content
                val rangeEnd = ctx.arguments.getValue("rangeEnd").jsonPrimitive.content
                val limit = if ("limit" in ctx.arguments) {
                    AapJsonNumbers.requireStrictInt(ctx.arguments["limit"], "limit")
                } else {
                    CalendarRepository.DEFAULT_LIST_LIMIT
                }
                val offset = if ("offset" in ctx.arguments) {
                    AapJsonNumbers.requireStrictInt(ctx.arguments["offset"], "offset")
                } else {
                    0
                }
                val page = repository.listEvents(
                    rangeStartIso = rangeStart,
                    rangeEndIso = rangeEnd,
                    limit = limit,
                    offset = offset
                )
                val out = buildJsonObject {
                    put("items", JsonArray(page.items.map { item ->
                        buildJsonObject {
                            put("eventId", item.eventId)
                            put("title", item.title)
                            put("startAt", item.startAtIso)
                            put("endAt", item.endAtIso)
                            put("timeZone", item.timeZone)
                            put("revision", item.revision)
                            put("updatedAt", item.updatedAtIso)
                        }
                    }))
                    put("totalCount", page.totalCount)
                    put("hasMore", page.hasMore)
                    put("nextOffset", page.nextOffset?.let { JsonPrimitive(it) } ?: JsonNull)
                }
                ToolExecutionOutcome(output = out)
            }
            .registerTool(getDescriptor) { ctx ->
                val eventId = ctx.arguments.getValue("eventId").jsonPrimitive.content
                val event = repository.getEvent(eventId)
                    ?: throw AapException(
                        AapErrorType.INVALID_ARGUMENTS,
                        "Calendar event not found for eventId='$eventId'"
                    )
                val out = buildJsonObject {
                    put("eventId", event.eventId)
                    put("title", event.title)
                    put("description", event.description)
                    put("startAt", event.startAtIso)
                    put("endAt", event.endAtIso)
                    put("timeZone", event.timeZone)
                    put("createdAt", event.createdAtIso)
                    put("updatedAt", event.updatedAtIso)
                    put("revision", event.revision)
                }
                ToolExecutionOutcome(output = out)
            }
            .registerTool(createDescriptor) { ctx ->
                val title = ctx.arguments.getValue("title").jsonPrimitive.content
                val description = ctx.arguments["description"]?.jsonPrimitive?.content ?: ""
                val startAt = ctx.arguments.getValue("startAt").jsonPrimitive.content
                val endAt = ctx.arguments.getValue("endAt").jsonPrimitive.content
                val timeZone = ctx.arguments.getValue("timeZone").jsonPrimitive.content
                val allowOverlap = ctx.arguments["allowOverlap"]?.jsonPrimitive?.booleanOrNull ?: false
                val key = ctx.idempotencyKey
                    ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Missing idempotencyKey")

                val result = repository.createEventIdempotent(
                    callerId = ctx.caller.callerId,
                    toolName = ctx.toolName,
                    idempotencyKey = key,
                    canonicalArgsHash = ctx.canonicalArgsHash,
                    title = title,
                    description = description,
                    startAtIso = startAt,
                    endAtIso = endAt,
                    timeZoneRaw = timeZone,
                    allowOverlap = allowOverlap
                )
                ToolExecutionOutcome(output = result.output, replayed = result.replayed)
            }
            .registerTool(updateDescriptor) { ctx ->
                val eventId = ctx.arguments.getValue("eventId").jsonPrimitive.content
                val expectedRevision = AapJsonNumbers.parseStrictLong(ctx.arguments["expectedRevision"])
                    ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Field 'expectedRevision' must be a strict integer")
                val title = ctx.arguments["title"]?.jsonPrimitive?.content
                val description = ctx.arguments["description"]?.jsonPrimitive?.content
                val startAt = ctx.arguments["startAt"]?.jsonPrimitive?.content
                val endAt = ctx.arguments["endAt"]?.jsonPrimitive?.content
                val timeZone = ctx.arguments["timeZone"]?.jsonPrimitive?.content
                val allowOverlap = ctx.arguments["allowOverlap"]?.jsonPrimitive?.booleanOrNull ?: false
                val key = ctx.idempotencyKey
                    ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Missing idempotencyKey")

                val result = repository.updateEventIdempotent(
                    callerId = ctx.caller.callerId,
                    toolName = ctx.toolName,
                    idempotencyKey = key,
                    canonicalArgsHash = ctx.canonicalArgsHash,
                    eventId = eventId,
                    expectedRevision = expectedRevision,
                    title = title,
                    description = description,
                    startAtIso = startAt,
                    endAtIso = endAt,
                    timeZoneRaw = timeZone,
                    allowOverlap = allowOverlap
                )
                ToolExecutionOutcome(output = result.output, replayed = result.replayed)
            }
            .registerTool(deleteDescriptor) { ctx ->
                val eventId = ctx.arguments.getValue("eventId").jsonPrimitive.content
                val key = ctx.idempotencyKey
                    ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Missing idempotencyKey")
                val result = repository.deleteEventIdempotent(
                    callerId = ctx.caller.callerId,
                    toolName = ctx.toolName,
                    idempotencyKey = key,
                    canonicalArgsHash = ctx.canonicalArgsHash,
                    eventId = eventId
                )
                ToolExecutionOutcome(output = result.output, replayed = result.replayed)
            }
            .build()
            .toDispatcher()
    }
}
