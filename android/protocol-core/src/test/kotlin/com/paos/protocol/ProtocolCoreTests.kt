package com.paos.protocol

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.UUID

class ProtocolCoreTests {

    private fun buildTestNotesDispatcher(): AapDispatcher {
        data class Note(val id: String, val title: String, val content: String, val createdAt: String)
        data class IdemEntry(val hash: String, val output: JsonObject)

        val notes = mutableListOf<Note>()
        val idem = mutableMapOf<Triple<String, String, String>, IdemEntry>()

        val createTool = object : AapToolHandler {
            override val descriptor = ToolDescriptor(
                name = "notes.create",
                description = "Create a new note in private storage.",
                inputSchema = buildJsonObject {
                    put("type", "object")
                    put("required", JsonArray(listOf(JsonPrimitive("title"), JsonPrimitive("content"))))
                    put("additionalProperties", false)
                    put("properties", buildJsonObject {
                        put("title", buildJsonObject {
                            put("type", "string")
                            put("minLength", 1)
                            put("maxLength", 200)
                        })
                        put("content", buildJsonObject {
                            put("type", "string")
                            put("minLength", 0)
                            put("maxLength", 16384)
                        })
                    })
                },
                outputSchema = buildJsonObject {
                    put("type", "object")
                    put("required", JsonArray(listOf(JsonPrimitive("noteId"), JsonPrimitive("title"), JsonPrimitive("createdAt"))))
                    put("additionalProperties", false)
                    put("properties", buildJsonObject {
                        put("noteId", buildJsonObject { put("type", "string"); put("minLength", 1) })
                        put("title", buildJsonObject { put("type", "string") })
                        put("createdAt", buildJsonObject { put("type", "string") })
                    })
                },
                requiredPermissions = listOf("notes.write"),
                sideEffect = SideEffect.WRITE,
                idempotency = IdempotencySpec(required = true)
            )

            override suspend fun execute(context: ToolExecutionContext): ToolExecutionOutcome {
                val key = Triple(context.caller.callerId, context.toolName, context.idempotencyKey!!)
                val existing = idem[key]
                if (existing != null) {
                    if (existing.hash == context.canonicalArgsHash) {
                        return ToolExecutionOutcome(output = existing.output, replayed = true)
                    } else {
                        throw AapException(AapErrorType.IDEMPOTENCY_CONFLICT, "Idempotency key reused with different arguments")
                    }
                }
                val title = context.arguments.getValue("title").jsonPrimitive.content
                val content = context.arguments.getValue("content").jsonPrimitive.content
                if (title.isBlank()) {
                    throw AapException(AapErrorType.INVALID_ARGUMENTS, "Note title must not be blank")
                }
                val note = Note(UUID.randomUUID().toString(), title, content, Instant.now().toString())
                notes.add(0, note)
                val out = buildJsonObject {
                    put("noteId", note.id)
                    put("title", note.title)
                    put("createdAt", note.createdAt)
                }
                idem[key] = IdemEntry(context.canonicalArgsHash, out)
                return ToolExecutionOutcome(output = out, replayed = false)
            }
        }

        val listTool = object : AapToolHandler {
            override val descriptor = ToolDescriptor(
                name = "notes.list",
                description = "List note summaries with bounded pagination.",
                inputSchema = buildJsonObject {
                    put("type", "object")
                    put("additionalProperties", false)
                    put("properties", buildJsonObject {
                        put("limit", buildJsonObject { put("type", "integer"); put("minimum", 1); put("maximum", 50) })
                        put("offset", buildJsonObject { put("type", "integer"); put("minimum", 0); put("maximum", 10000) })
                    })
                },
                outputSchema = buildJsonObject {
                    put("type", "object")
                    put("required", JsonArray(listOf(JsonPrimitive("items"), JsonPrimitive("totalCount"), JsonPrimitive("hasMore"))))
                    put("additionalProperties", false)
                    put("properties", buildJsonObject {
                        put("items", buildJsonObject {
                            put("type", "array")
                            put("maxItems", 50)
                            put("items", buildJsonObject {
                                put("type", "object")
                                put("required", JsonArray(listOf(JsonPrimitive("noteId"), JsonPrimitive("title"), JsonPrimitive("createdAt"), JsonPrimitive("contentLength"))))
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
                        put("nextOffset", buildJsonObject { put("type", JsonArray(listOf(JsonPrimitive("integer"), JsonPrimitive("null")))) })
                    })
                },
                requiredPermissions = listOf("notes.read"),
                sideEffect = SideEffect.READ_ONLY,
                idempotency = IdempotencySpec(required = false)
            )

            override suspend fun execute(context: ToolExecutionContext): ToolExecutionOutcome {
                val limit = context.arguments["limit"]?.jsonPrimitive?.intOrNull ?: 20
                val offset = context.arguments["offset"]?.jsonPrimitive?.intOrNull ?: 0
                val slice = notes.drop(offset).take(limit)
                val hasMore = offset + slice.size < notes.size
                val out = buildJsonObject {
                    put("items", JsonArray(slice.map { n ->
                        buildJsonObject {
                            put("noteId", n.id)
                            put("title", n.title)
                            put("createdAt", n.createdAt)
                            put("contentLength", n.content.length)
                        }
                    }))
                    put("totalCount", notes.size)
                    put("hasMore", hasMore)
                    put("nextOffset", if (hasMore) JsonPrimitive(offset + slice.size) else JsonNull)
                }
                return ToolExecutionOutcome(output = out)
            }
        }

        val getTool = object : AapToolHandler {
            override val descriptor = ToolDescriptor(
                name = "notes.get",
                description = "Fetch a single note by noteId.",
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
                    put("required", JsonArray(listOf(JsonPrimitive("noteId"), JsonPrimitive("title"), JsonPrimitive("content"), JsonPrimitive("createdAt"))))
                    put("additionalProperties", false)
                    put("properties", buildJsonObject {
                        put("noteId", buildJsonObject { put("type", "string") })
                        put("title", buildJsonObject { put("type", "string") })
                        put("content", buildJsonObject { put("type", "string") })
                        put("createdAt", buildJsonObject { put("type", "string") })
                    })
                },
                requiredPermissions = listOf("notes.read"),
                sideEffect = SideEffect.READ_ONLY,
                idempotency = IdempotencySpec(required = false)
            )

            override suspend fun execute(context: ToolExecutionContext): ToolExecutionOutcome {
                val noteId = context.arguments.getValue("noteId").jsonPrimitive.content
                val note = notes.firstOrNull { it.id == noteId }
                    ?: throw AapException(AapErrorType.INVALID_ARGUMENTS, "Note not found: $noteId")
                return ToolExecutionOutcome(output = buildJsonObject {
                    put("noteId", note.id)
                    put("title", note.title)
                    put("content", note.content)
                    put("createdAt", note.createdAt)
                })
            }
        }

        return AapDispatcher(
            appInfo = AppDescribeResult(
                appId = "paos.notes",
                appName = "PAOS Notes",
                appVersion = "0.1.0"
            ),
            handlers = listOf(createTool, listTool, getTool)
        )
    }

    @Test
    fun conformanceVectorsPassOverInMemoryTransport() = runTest {
        val vectorFile = listOf(
            File("tests/conformance/aap-v0.1-vectors.json"),
            File("../../tests/conformance/aap-v0.1-vectors.json")
        ).first { it.exists() }

        val transport = InMemoryAapTransport(buildTestNotesDispatcher())
        val results = AapConformanceRunner.runSuite(vectorFile.readText(), transport)
        assertTrue("Expected non-empty conformance suite", results.isNotEmpty())
        val failures = results.filterNot { it.passed }
        assertEquals("Conformance failures: $failures", emptyList<ConformanceCaseResult>(), failures)
    }

    @Test
    fun enforces64KiBRequestLimit() = runTest {
        val transport = InMemoryAapTransport(buildTestNotesDispatcher())
        val oversized = "a".repeat(AapConstants.MAX_PAYLOAD_BYTES + 100)
        val rawReq = """{"jsonrpc":"2.0","id":"big-1","method":"tools/call","params":{"protocolVersion":"0.1","name":"notes.create","idempotencyKey":"idem-oversized-01","arguments":{"title":"t","content":"$oversized"}}}"""
        val resp = AapCodec.parseResponse(
            transport.sendRaw(rawReq, CallerContext("test", setOf("notes.write")))
        )
        assertTrue(resp.isError)
        assertEquals(AapErrorType.PAYLOAD_TOO_LARGE.name, resp.error?.data?.errorType)
    }

    @Test
    fun enforcesTimeoutAndAppUnavailable() = runTest {
        val slowTransport = InMemoryAapTransport(buildTestNotesDispatcher(), simulatedDelayMs = 2_000L)
        val client = AapClient(slowTransport)
        val timeoutResp = client.describe(CallerContext("test", emptySet()), timeoutMs = 50L)
        assertTrue(timeoutResp.isError)
        assertEquals(AapErrorType.EXECUTION_TIMEOUT.name, timeoutResp.error?.data?.errorType)

        slowTransport.available = false
        val unavailableResp = client.describe(CallerContext("test", emptySet()), timeoutMs = 1_000L)
        assertTrue(unavailableResp.isError)
        assertEquals(AapErrorType.APP_UNAVAILABLE.name, unavailableResp.error?.data?.errorType)
    }

    @Test
    fun strictIntegerValidationRejectsFloatExponentAndString() {
        val schema = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                put("limit", buildJsonObject { put("type", "integer"); put("minimum", 1); put("maximum", 50) })
            })
        }
        assertTrue(JsonSchemaValidator.validate(schema, buildJsonObject { put("limit", 10) }).isEmpty())
        assertFalse(JsonSchemaValidator.validate(schema, buildJsonObject { put("limit", 10.5) }).isEmpty())
        assertFalse(JsonSchemaValidator.validate(schema, buildJsonObject { put("limit", 10.0) }).isEmpty())
        val expElem = AapCodec.json.parseToJsonElement("""{"limit": 1e1}""")
        assertFalse("Exponent 1e1 must be rejected as strict integer", JsonSchemaValidator.validate(schema, expElem).isEmpty())
        assertFalse(JsonSchemaValidator.validate(schema, buildJsonObject { put("limit", "10") }).isEmpty())
        assertFalse(JsonSchemaValidator.validate(schema, buildJsonObject { put("limit", true) }).isEmpty())

        // Verify number type accepts decimal & finite scientific notation
        val numSchema = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                put("score", buildJsonObject { put("type", "number"); put("minimum", 0); put("maximum", 100) })
            })
        }
        assertTrue(JsonSchemaValidator.validate(numSchema, AapCodec.json.parseToJsonElement("""{"score": 1e1}""")).isEmpty())
        assertTrue(JsonSchemaValidator.validate(numSchema, AapCodec.json.parseToJsonElement("""{"score": 12.5}""")).isEmpty())
        assertFalse(JsonSchemaValidator.validate(numSchema, AapCodec.json.parseToJsonElement("""{"score": 1e5}""")).isEmpty())
    }

    @Test
    fun rejectsUnsupportedSchemaConstraints() {
        val unsupportedRef = buildJsonObject {
            put("type", "object")
            put("\$ref", "#/defs/Foo")
        }
        assertFalse(JsonSchemaValidator.validateSchemaDefinition(unsupportedRef).isEmpty())

        val unsupportedFormat = buildJsonObject {
            put("type", "string")
            put("format", "email")
        }
        assertFalse(JsonSchemaValidator.validateSchemaDefinition(unsupportedFormat).isEmpty())

        val invertedBounds = buildJsonObject {
            put("type", "string")
            put("minLength", 10)
            put("maxLength", 5)
        }
        assertFalse(JsonSchemaValidator.validateSchemaDefinition(invertedBounds).isEmpty())

        val objectAdditionalProps = buildJsonObject {
            put("type", "object")
            put("additionalProperties", buildJsonObject { put("type", "string") })
        }
        assertFalse(JsonSchemaValidator.validateSchemaDefinition(objectAdditionalProps).isEmpty())

        // AapDispatcher must fail fast on unsupported schema constraints
        var threw = false
        try {
            AapDispatcher(
                appInfo = AppDescribeResult(appId = "paos.bad", appName = "Bad", appVersion = "0.1.0"),
                handlers = listOf(object : AapToolHandler {
                    override val descriptor = ToolDescriptor(
                        name = "bad.tool",
                        description = "Uses unsupported oneOf",
                        inputSchema = buildJsonObject {
                            put("type", "object")
                            put("oneOf", JsonArray(emptyList()))
                        },
                        outputSchema = buildJsonObject { put("type", "object") },
                        requiredPermissions = emptyList(),
                        sideEffect = SideEffect.READ_ONLY,
                        idempotency = IdempotencySpec(required = false)
                    )
                    override suspend fun execute(context: ToolExecutionContext) = ToolExecutionOutcome(buildJsonObject {})
                })
            )
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Dispatcher must reject unsupported schema keyword at registration", threw)
    }

    @Test
    fun clientRejectsMalformedMismatchedAndOversizedResponsesWithoutCrash() = runTest {
        val caller = CallerContext("test", setOf("notes.read"))

        fun clientReturning(rawReply: String): AapClient = AapClient(object : AapTransport {
            override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String = rawReply
        })

        // 1. Mismatched response ID
        val wrongIdResp = clientReturning(
            """{"jsonrpc":"2.0","id":"wrong-id","result":{"protocolVersion":"0.1","toolName":"notes.list","output":{}}}"""
        ).callTool(caller, "notes.list", buildJsonObject {})
        assertTrue(wrongIdResp.isError)
        assertEquals(AapErrorType.EXECUTION_FAILED.name, wrongIdResp.error?.data?.errorType)

        // 2. Both result (null) and error present -> violates mutual exclusion
        val bothKeysResp = AapClient(object : AapTransport {
            override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String {
                val id = AapCodec.parseRequest(requestJson).getOrThrow().id
                return """{"jsonrpc":"2.0","id":$id,"result":null,"error":{"code":-32001,"message":"x","data":{"errorType":"TOOL_NOT_FOUND","retryable":false}}}"""
            }
        }).callTool(caller, "notes.list", buildJsonObject {})
        assertTrue(bothKeysResp.isError)
        assertEquals(AapErrorType.EXECUTION_FAILED.name, bothKeysResp.error?.data?.errorType)

        // 3. Wrong toolName in tools/call result
        val wrongToolResp = AapClient(object : AapTransport {
            override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String {
                val id = AapCodec.parseRequest(requestJson).getOrThrow().id
                return """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"0.1","toolName":"notes.other","output":{}}}"""
            }
        }).callTool(caller, "notes.list", buildJsonObject {})
        assertTrue(wrongToolResp.isError)
        assertEquals(AapErrorType.EXECUTION_FAILED.name, wrongToolResp.error?.data?.errorType)

        // 4. Wrong protocolVersion in tools/call result
        val wrongVerResp = AapClient(object : AapTransport {
            override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String {
                val id = AapCodec.parseRequest(requestJson).getOrThrow().id
                return """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"9.9","toolName":"notes.list","output":{}}}"""
            }
        }).callTool(caller, "notes.list", buildJsonObject {})
        assertTrue(wrongVerResp.isError)
        assertEquals(AapErrorType.EXECUTION_FAILED.name, wrongVerResp.error?.data?.errorType)

        // 5. Oversized >64 KiB response
        val oversizedResp = clientReturning("x".repeat(AapConstants.MAX_PAYLOAD_BYTES + 128))
            .callTool(caller, "notes.list", buildJsonObject {})
        assertTrue(oversizedResp.isError)
        assertEquals(AapErrorType.EXECUTION_FAILED.name, oversizedResp.error?.data?.errorType)

        // 6. Malformed JSON & throwing transport never crash caller
        val brokenJson = clientReturning("{not-json").callTool(caller, "notes.list", buildJsonObject {})
        assertTrue(brokenJson.isError)
        assertEquals(AapErrorType.EXECUTION_FAILED.name, brokenJson.error?.data?.errorType)

        val throwingClient = AapClient(object : AapTransport {
            override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String {
                throw IllegalStateException("unexpected transport crash")
            }
        })
        val crashHandled = throwingClient.callTool(caller, "notes.list", buildJsonObject {})
        assertTrue(crashHandled.isError)
        assertEquals(AapErrorType.EXECUTION_FAILED.name, crashHandled.error?.data?.errorType)

        // 7. Mismatched error code vs errorType (e.g. -32001 with PERMISSION_DENIED) rejected as EXECUTION_FAILED
        val codeMismatch = AapClient(object : AapTransport {
            override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String {
                val id = AapCodec.parseRequest(requestJson).getOrThrow().id
                return """{"jsonrpc":"2.0","id":$id,"error":{"code":-32001,"message":"bad","data":{"errorType":"PERMISSION_DENIED","retryable":false}}}"""
            }
        }).callTool(caller, "notes.list", buildJsonObject {})
        assertTrue(codeMismatch.isError)
        assertEquals(AapErrorType.EXECUTION_FAILED.name, codeMismatch.error?.data?.errorType)
    }

    @Test
    fun aapClientPropagatesCancellationExceptionAndSupportsBackwardCompatibleDataClassification() = runTest {
        val caller = CallerContext("gateway:test", setOf("notes.read"))

        // 1. AapClient MUST NOT swallow CancellationException
        val cancellingTransport = object : AapTransport {
            override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String {
                throw kotlinx.coroutines.CancellationException("caller cancelled")
            }
        }
        var caughtCancel = false
        try {
            AapClient(cancellingTransport).callTool(caller, "notes.list", buildJsonObject {})
        } catch (_: kotlinx.coroutines.CancellationException) {
            caughtCancel = true
        }
        assertTrue("AapClient must propagate CancellationException", caughtCancel)

        // 2. Old tools/list without outputDataClassification deserializes as null; new values deserialize cleanly
        val mixedToolsJson = """
            {
              "protocolVersion": "0.1",
              "appId": "paos.compat",
              "tools": [
                {
                  "name": "legacy.tool",
                  "description": "Legacy app without classification",
                  "inputSchema": {"type": "object"},
                  "outputSchema": {"type": "object"},
                  "requiredPermissions": [],
                  "sideEffect": "read_only",
                  "idempotency": {"required": false, "scope": "none"}
                },
                {
                  "name": "modern.sensitive",
                  "description": "Modern app declaring sensitive",
                  "inputSchema": {"type": "object"},
                  "outputSchema": {"type": "object"},
                  "requiredPermissions": [],
                  "sideEffect": "read_only",
                  "idempotency": {"required": false, "scope": "none"},
                  "outputDataClassification": "sensitive"
                }
              ]
            }
        """.trimIndent()
        val parsed = AapCodec.json.decodeFromString(ToolsListResult.serializer(), mixedToolsJson)
        assertEquals(null, parsed.tools[0].outputDataClassification)
        assertEquals(DataClassification.SENSITIVE, parsed.tools[1].outputDataClassification)
    }
}
