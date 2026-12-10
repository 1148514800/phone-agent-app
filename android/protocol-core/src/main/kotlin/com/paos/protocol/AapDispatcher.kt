package com.paos.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

data class ToolExecutionContext(
    val caller: CallerContext,
    val toolName: String,
    val arguments: JsonObject,
    val idempotencyKey: String?,
    val canonicalArgsHash: String
)

data class ToolExecutionOutcome(
    val output: JsonObject,
    val replayed: Boolean = false
)

interface AapToolHandler {
    val descriptor: ToolDescriptor
    suspend fun execute(context: ToolExecutionContext): ToolExecutionOutcome
}

/**
 * Pure-Kotlin, transport-independent AAP v0.1 dispatcher.
 * Enforces envelope validity, protocol versions, permissions, idempotencyKey rules,
 * inputSchema validation, outputSchema validation, and 64 KiB payload limits.
 */
class AapDispatcher(
    private val appInfo: AppDescribeResult,
    handlers: List<AapToolHandler>,
    private val instanceGenerationProvider: (() -> String?)? = null
) {
    private val toolsByName: Map<String, AapToolHandler> = handlers.associateBy { it.descriptor.name }

    init {
        require(handlers.size == toolsByName.size) {
            "Duplicate tool names registered in AapDispatcher"
        }
        handlers.forEach { handler ->
            val d = handler.descriptor
            JsonSchemaValidator.requireSupportedSchema(d.inputSchema, "inputSchema for '${d.name}'")
            JsonSchemaValidator.requireSupportedSchema(d.outputSchema, "outputSchema for '${d.name}'")
            if (d.sideEffect != SideEffect.READ_ONLY) {
                require(d.idempotency.required) {
                    "Non-read-only tool '${d.name}' MUST require idempotency in AAP v0.1"
                }
            }
        }
    }

    suspend fun handleRaw(rawRequestJson: String, caller: CallerContext): String {
        val parsedResult = AapCodec.parseRequest(rawRequestJson)
        val request = parsedResult.getOrElse { err ->
            val aapErr = err as? AapException
                ?: AapException(AapErrorType.INVALID_REQUEST, err.message ?: "Invalid request")
            return AapCodec.encodeResponse(
                AapResponseEnvelope.error(
                    id = JsonNull,
                    errorType = aapErr.errorType,
                    message = aapErr.message,
                    details = aapErr.details,
                    retryable = aapErr.retryable
                )
            )
        }

        val response = try {
            when (request.method) {
                AapConstants.METHOD_APP_DESCRIBE -> handleDescribe(request)
                AapConstants.METHOD_TOOLS_LIST -> handleToolsList(request)
                AapConstants.METHOD_TOOLS_CALL -> handleToolsCall(request, caller)
                else -> AapResponseEnvelope.error(
                    id = request.id,
                    errorType = AapErrorType.METHOD_NOT_FOUND,
                    message = "Unsupported AAP method: ${request.method}"
                )
            }
        } catch (e: AapException) {
            AapResponseEnvelope.error(
                id = request.id,
                errorType = e.errorType,
                message = e.message,
                details = e.details,
                retryable = e.retryable
            )
        } catch (_: Exception) {
            // Never leak raw exception internals or private user content
            AapResponseEnvelope.error(
                id = request.id,
                errorType = AapErrorType.EXECUTION_FAILED,
                message = "Internal tool execution failure"
            )
        }

        return AapCodec.encodeResponse(response)
    }

    private fun handleDescribe(request: ParsedAapRequest): AapResponseEnvelope {
        validateOptionalProtocolVersion(request.params)
        val liveGen = instanceGenerationProvider?.invoke() ?: appInfo.instanceGeneration
        val effectiveInfo = if (liveGen != null && liveGen != appInfo.instanceGeneration) {
            appInfo.copy(instanceGeneration = liveGen)
        } else {
            appInfo
        }
        val resultJson = AapCodec.json.encodeToJsonElement(effectiveInfo).jsonObject
        return AapResponseEnvelope.success(request.id, resultJson)
    }

    /** Returns a copy of this dispatcher bound to a live per-app instance generation supplier. */
    fun withInstanceGenerationProvider(provider: () -> String?): AapDispatcher =
        AapDispatcher(appInfo = appInfo, handlers = toolsByName.values.toList(), instanceGenerationProvider = provider)

    private fun handleToolsList(request: ParsedAapRequest): AapResponseEnvelope {
        validateOptionalProtocolVersion(request.params)
        val result = ToolsListResult(
            protocolVersion = AapConstants.PROTOCOL_VERSION,
            appId = appInfo.appId,
            tools = toolsByName.values.map { it.descriptor }.sortedBy { it.name }
        )
        val resultJson = AapCodec.json.encodeToJsonElement(result).jsonObject
        return AapResponseEnvelope.success(request.id, resultJson)
    }

    private suspend fun handleToolsCall(
        request: ParsedAapRequest,
        caller: CallerContext
    ): AapResponseEnvelope {
        val params = request.params

        // 1. Protocol version is REQUIRED for tools/call
        val versionElem = params["protocolVersion"]
        val version = (versionElem as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw AapException(
                errorType = AapErrorType.INVALID_ARGUMENTS,
                message = "Parameter 'protocolVersion' is required and must be a string"
            )
        if (version !in appInfo.supportedProtocolVersions) {
            throw AapException(
                errorType = AapErrorType.UNSUPPORTED_PROTOCOL_VERSION,
                message = "Unsupported protocolVersion '$version'; supported: ${appInfo.supportedProtocolVersions.joinToString()}",
                details = buildJsonObject {
                    put("requested", version)
                    put("supported", JsonArray(appInfo.supportedProtocolVersions.map { JsonPrimitive(it) }))
                }
            )
        }

        // 2. Tool name lookup
        val toolName = (params["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw AapException(
                errorType = AapErrorType.INVALID_ARGUMENTS,
                message = "Parameter 'name' is required and must be a string"
            )

        val handler = toolsByName[toolName]
            ?: throw AapException(
                errorType = AapErrorType.TOOL_NOT_FOUND,
                message = "Tool '$toolName' is not registered by '${appInfo.appId}'",
                details = buildJsonObject { put("toolName", toolName) }
            )

        val descriptor = handler.descriptor

        // 3. Enforce required permissions BEFORE touching arguments/DB
        val missingPermissions = descriptor.requiredPermissions.filterNot { it in caller.grantedPermissions }
        if (missingPermissions.isNotEmpty()) {
            throw AapException(
                errorType = AapErrorType.PERMISSION_DENIED,
                message = "Missing required permission(s): ${missingPermissions.joinToString()}",
                details = buildJsonObject {
                    put("missingPermissions", JsonArray(missingPermissions.map { JsonPrimitive(it) }))
                }
            )
        }

        // 4. Enforce idempotencyKey for write / idempotent tools
        val idempotencyKeyElem = params["idempotencyKey"]
        val idempotencyKey: String? = when (idempotencyKeyElem) {
            null, is JsonNull -> null
            is JsonPrimitive -> if (idempotencyKeyElem.isString) idempotencyKeyElem.content else {
                throw AapException(AapErrorType.INVALID_ARGUMENTS, "Parameter 'idempotencyKey' must be a string")
            }
            else -> throw AapException(AapErrorType.INVALID_ARGUMENTS, "Parameter 'idempotencyKey' must be a string")
        }

        if (descriptor.idempotency.required) {
            if (idempotencyKey == null || !AapConstants.IDEMPOTENCY_KEY_REGEX.matches(idempotencyKey)) {
                throw AapException(
                    errorType = AapErrorType.INVALID_ARGUMENTS,
                    message = "Write tool '$toolName' requires a valid 'idempotencyKey' (8-128 chars matching [A-Za-z0-9._:-])",
                    details = buildJsonObject { put("field", "idempotencyKey") }
                )
            }
        }

        // 4b. Phase 3.8.1 P1-01: Target-APP execution-side instance generation verification.
        // Verified strictly BEFORE invoking business tool handler to close the check-to-dispatch TOCTOU window.
        val expectedGenElem = params["expectedAppInstanceGeneration"]
        val expectedAppInstanceGeneration: String? = when (expectedGenElem) {
            null, is JsonNull -> null
            is JsonPrimitive -> {
                if (!expectedGenElem.isString || expectedGenElem.content.isBlank() || expectedGenElem.content.length > 128) {
                    throw AapException(
                        errorType = AapErrorType.INVALID_ARGUMENTS,
                        message = "Parameter 'expectedAppInstanceGeneration' must be a non-blank string (1..128 chars)"
                    )
                }
                expectedGenElem.content
            }
            else -> throw AapException(
                errorType = AapErrorType.INVALID_ARGUMENTS,
                message = "Parameter 'expectedAppInstanceGeneration' must be a string"
            )
        }
        if (expectedAppInstanceGeneration != null) {
            val liveInstanceGen = (instanceGenerationProvider?.invoke() ?: appInfo.instanceGeneration)
                ?.takeIf { it.isNotBlank() }
            if (liveInstanceGen == null || liveInstanceGen != expectedAppInstanceGeneration) {
                throw AapException(
                    errorType = AapErrorType.APP_INSTANCE_CHANGED,
                    message = "Target app '${appInfo.appId}' instance generation mismatch or unavailable; execution rejected before business side effects.",
                    details = buildJsonObject {
                        put("reason", "APP_INSTANCE_CHANGED")
                        put("dispatched", false)
                    },
                    retryable = false
                )
            }
        }

        // 5. Validate arguments against tool inputSchema
        val argsElem = params["arguments"]
        val arguments: JsonObject = when (argsElem) {
            null, is JsonNull -> JsonObject(emptyMap())
            is JsonObject -> argsElem
            else -> throw AapException(
                errorType = AapErrorType.INVALID_ARGUMENTS,
                message = "Parameter 'arguments' must be a JSON object"
            )
        }

        val inputViolations = JsonSchemaValidator.validate(descriptor.inputSchema, arguments)
        if (inputViolations.isNotEmpty()) {
            val first = inputViolations.first()
            throw AapException(
                errorType = AapErrorType.INVALID_ARGUMENTS,
                message = "Input validation failed at ${first.path}: ${first.message}",
                details = buildJsonObject {
                    put("violations", JsonArray(inputViolations.map { v ->
                        buildJsonObject {
                            put("path", v.path)
                            put("message", v.message)
                        }
                    }))
                }
            )
        }

        // 6. Execute business logic
        val canonicalHash = CanonicalJson.sha256Hex(arguments)
        val outcome = handler.execute(
            ToolExecutionContext(
                caller = caller,
                toolName = toolName,
                arguments = arguments,
                idempotencyKey = idempotencyKey,
                canonicalArgsHash = canonicalHash
            )
        )

        // 7. Enforce outputSchema before returning
        val outputViolations = JsonSchemaValidator.validate(descriptor.outputSchema, outcome.output)
        if (outputViolations.isNotEmpty()) {
            val first = outputViolations.first()
            throw AapException(
                errorType = AapErrorType.EXECUTION_FAILED,
                message = "Tool output violated declared outputSchema at ${first.path}: ${first.message}"
            )
        }

        val callResult = ToolsCallResult(
            protocolVersion = AapConstants.PROTOCOL_VERSION,
            toolName = toolName,
            output = outcome.output,
            replayed = outcome.replayed
        )
        return AapResponseEnvelope.success(
            id = request.id,
            result = AapCodec.json.encodeToJsonElement(callResult).jsonObject
        )
    }

    private fun validateOptionalProtocolVersion(params: JsonObject) {
        val versionElem = params["protocolVersion"] ?: return
        if (versionElem is JsonNull) return
        val version = (versionElem as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw AapException(
                errorType = AapErrorType.INVALID_ARGUMENTS,
                message = "Parameter 'protocolVersion' must be a string"
            )
        if (version !in appInfo.supportedProtocolVersions) {
            throw AapException(
                errorType = AapErrorType.UNSUPPORTED_PROTOCOL_VERSION,
                message = "Unsupported protocolVersion '$version'; supported: ${appInfo.supportedProtocolVersions.joinToString()}",
                details = buildJsonObject {
                    put("requested", version)
                    put("supported", JsonArray(appInfo.supportedProtocolVersions.map { JsonPrimitive(it) }))
                }
            )
        }
    }
}
