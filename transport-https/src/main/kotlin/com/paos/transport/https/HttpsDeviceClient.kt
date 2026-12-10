package com.paos.transport.https

import com.paos.agent.core.SafeErrorSanitizer
import com.paos.network.DeviceAppsListParams
import com.paos.network.DeviceAppsListResult
import com.paos.network.DeviceDescribeParams
import com.paos.network.DeviceDescribeResult
import com.paos.network.DeviceErrorType
import com.paos.network.DeviceKeyMaterial
import com.paos.network.DeviceProtocol
import com.paos.network.DeviceToolCallParams
import com.paos.network.DeviceToolCallResult
import com.paos.network.DeviceToolsListParams
import com.paos.network.DeviceToolsListResult
import com.paos.network.EgressStatus
import com.paos.network.TrustedPeerDevice
import com.paos.protocol.AapCodec
import com.paos.protocol.AapJsonNumbers
import com.paos.protocol.JsonSchemaValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed class RemoteRpcResult<out T> {
    data class Success<T>(val value: T) : RemoteRpcResult<T>()
    data class Failure(
        val errorType: DeviceErrorType,
        val safeMessage: String,
        val outcomeUncertain: Boolean = false,
        val preSendFailure: Boolean = false,
        val httpStatus: Int? = null
    ) : RemoteRpcResult<Nothing>()
}

/**
 * Mutual TLS (mTLS) HTTPS JSON-RPC 2.0 client (Phase 3 & Phase 3.1).
 *
 * Phase 3.1 Hardening (Section 4):
 * - Strictly validates BOTH success AND error envelopes:
 *   - Request ID matching on BOTH success and error responses (null ID allowed ONLY for PARSE_ERROR / INVALID_REQUEST / PAYLOAD_TOO_LARGE).
 *   - Error code <-> DeviceErrorType consistency validation.
 *   - Protocol version (`0.1`), `deviceId`, `appId`, `toolName`, `status`, `egressStatus`, and `outputSchema` validation!
 * - Any untrusted/invalid response after sending a write call is conservatively marked `OUTCOME_UNKNOWN`.
 */
class HttpsDeviceClient(
    private val localKeyMaterialProvider: () -> DeviceKeyMaterial,
    private val connectTimeoutMs: Int = DeviceProtocol.DEFAULT_CONNECT_TIMEOUT_MS.toInt(),
    private val defaultReadTimeoutMs: Int = DeviceProtocol.DEFAULT_READ_TIMEOUT_MS.toInt(),
    private val maxPayloadBytes: Int = DeviceProtocol.MAX_PAYLOAD_BYTES
) {
    suspend fun describeDevice(
        peer: TrustedPeerDevice,
        timeoutMs: Int = DeviceProtocol.DEFAULT_DISCOVERY_TIMEOUT_MS.toInt(),
        claimedDeviceIdOverride: String? = null
    ): RemoteRpcResult<DeviceDescribeResult> {
        val localId = localKeyMaterialProvider().identity.deviceId
        val params = DeviceDescribeParams(
            protocolVersion = DeviceProtocol.PROTOCOL_VERSION,
            claimedDeviceId = claimedDeviceIdOverride ?: localId
        )
        return callRpc(
            peer = peer,
            method = DeviceProtocol.METHOD_DEVICE_DESCRIBE,
            paramsObj = AapCodec.json.encodeToJsonElement(DeviceDescribeParams.serializer(), params).jsonObject,
            resultSerializer = DeviceDescribeResult.serializer(),
            isWrite = false,
            readTimeoutMs = timeoutMs,
            expectedServerDeviceId = peer.deviceId
        )
    }

    suspend fun listApps(
        peer: TrustedPeerDevice,
        timeoutMs: Int = DeviceProtocol.DEFAULT_DISCOVERY_TIMEOUT_MS.toInt()
    ): RemoteRpcResult<DeviceAppsListResult> {
        val localId = localKeyMaterialProvider().identity.deviceId
        val params = DeviceAppsListParams(
            protocolVersion = DeviceProtocol.PROTOCOL_VERSION,
            claimedDeviceId = localId
        )
        return callRpc(
            peer = peer,
            method = DeviceProtocol.METHOD_DEVICE_APPS_LIST,
            paramsObj = AapCodec.json.encodeToJsonElement(DeviceAppsListParams.serializer(), params).jsonObject,
            resultSerializer = DeviceAppsListResult.serializer(),
            isWrite = false,
            readTimeoutMs = timeoutMs,
            expectedServerDeviceId = peer.deviceId
        )
    }

    suspend fun listTools(
        peer: TrustedPeerDevice,
        appId: String,
        timeoutMs: Int = DeviceProtocol.DEFAULT_DISCOVERY_TIMEOUT_MS.toInt()
    ): RemoteRpcResult<DeviceToolsListResult> {
        val localId = localKeyMaterialProvider().identity.deviceId
        val params = DeviceToolsListParams(
            protocolVersion = DeviceProtocol.PROTOCOL_VERSION,
            appId = appId,
            claimedDeviceId = localId
        )
        val res = callRpc(
            peer = peer,
            method = DeviceProtocol.METHOD_DEVICE_TOOLS_LIST,
            paramsObj = AapCodec.json.encodeToJsonElement(DeviceToolsListParams.serializer(), params).jsonObject,
            resultSerializer = DeviceToolsListResult.serializer(),
            isWrite = false,
            readTimeoutMs = timeoutMs,
            expectedServerDeviceId = peer.deviceId
        )
        if (res is RemoteRpcResult.Success && res.value.appId != appId) {
            return RemoteRpcResult.Failure(
                errorType = DeviceErrorType.PROTOCOL_RESPONSE_INVALID,
                safeMessage = "device/tools/list response appId '${res.value.appId}' did not match requested '$appId'."
            )
        }
        return res
    }

    suspend fun callTool(
        peer: TrustedPeerDevice,
        appId: String,
        toolName: String,
        arguments: JsonObject,
        operationId: String? = null,
        isWrite: Boolean = false,
        expectedOutputSchema: JsonObject? = null,
        toolTimeoutMs: Long = 10_000L,
        readTimeoutMs: Int = defaultReadTimeoutMs,
        claimedDeviceIdOverride: String? = null
    ): RemoteRpcResult<DeviceToolCallResult> {
        val localId = localKeyMaterialProvider().identity.deviceId
        val params = DeviceToolCallParams(
            protocolVersion = DeviceProtocol.PROTOCOL_VERSION,
            appId = appId,
            toolName = toolName,
            arguments = arguments,
            operationId = operationId,
            timeoutMs = toolTimeoutMs,
            claimedDeviceId = claimedDeviceIdOverride ?: localId
        )
        val rawRes = callRpc(
            peer = peer,
            method = DeviceProtocol.METHOD_DEVICE_TOOLS_CALL,
            paramsObj = AapCodec.json.encodeToJsonElement(DeviceToolCallParams.serializer(), params).jsonObject,
            resultSerializer = DeviceToolCallResult.serializer(),
            isWrite = isWrite,
            readTimeoutMs = readTimeoutMs,
            expectedServerDeviceId = peer.deviceId
        )
        if (rawRes !is RemoteRpcResult.Success) return rawRes

        // Phase 3.1 & Phase 3.8 Section 3.2 Problem C:
        // Strict tool identity, executionSucceeded, outcomeUncertain, status, egress consistency, and outputSchema verification!
        // NEVER treat HTTP 200 JSON-RPC "result" with failure/uncertain/contradictory fields as execution success!
        val result = rawRes.value
        val failureOutcome = evaluateToolCallResultFailure(
            result = result,
            expectedDeviceId = peer.deviceId,
            expectedAppId = appId,
            expectedToolName = toolName,
            expectedOutputSchema = expectedOutputSchema,
            isWrite = isWrite
        )
        if (failureOutcome != null) {
            return failureOutcome
        }
        return rawRes
    }

    private fun evaluateToolCallResultFailure(
        result: DeviceToolCallResult,
        expectedDeviceId: String,
        expectedAppId: String,
        expectedToolName: String,
        expectedOutputSchema: JsonObject?,
        isWrite: Boolean
    ): RemoteRpcResult.Failure? {
        if (result.protocolVersion != DeviceProtocol.PROTOCOL_VERSION) {
            return protocolInvalidFailure(
                isWrite,
                "protocolVersion mismatch (expected=${DeviceProtocol.PROTOCOL_VERSION}, actual=${result.protocolVersion})",
                200
            )
        }
        if (result.deviceId != expectedDeviceId) {
            return protocolInvalidFailure(
                isWrite,
                "deviceId mismatch (expected=$expectedDeviceId, actual=${result.deviceId})",
                200
            )
        }
        if (result.appId != expectedAppId) {
            return protocolInvalidFailure(
                isWrite,
                "appId mismatch (expected=$expectedAppId, actual=${result.appId})",
                200
            )
        }
        if (result.toolName != expectedToolName) {
            return protocolInvalidFailure(
                isWrite,
                "toolName mismatch (expected=$expectedToolName, actual=${result.toolName})",
                200
            )
        }
        // Explicitly reject non-success / uncertain execution results packed inside a 200 JSON-RPC result!
        if (result.outcomeUncertain || result.status == "OUTCOME_UNKNOWN" || result.status == "TIMEOUT_OUTCOME_UNKNOWN") {
            return RemoteRpcResult.Failure(
                errorType = if (result.status == "TIMEOUT_OUTCOME_UNKNOWN") DeviceErrorType.EXECUTION_TIMEOUT else DeviceErrorType.OUTCOME_UNKNOWN,
                safeMessage = SafeErrorSanitizer.sanitize(
                    result.egressMessage,
                    "Remote tool reported uncertain outcome (${result.status}); do not blindly repeat write."
                ),
                outcomeUncertain = true,
                httpStatus = 200
            )
        }
        if (!result.executionSucceeded) {
            val mappedType = when (result.status) {
                "BUSINESS_REJECTED" -> DeviceErrorType.BUSINESS_REJECTED
                "INVALID_ARGUMENTS" -> DeviceErrorType.INVALID_ARGUMENTS
                "DENIED_PERMISSION", "DEVICE_PERMISSION_DENIED" -> DeviceErrorType.DEVICE_PERMISSION_DENIED
                "DENIED_UNAVAILABLE", "APP_UNAVAILABLE" -> DeviceErrorType.APP_UNAVAILABLE
                "USER_CANCELLED", "CLIENT_DISCONNECTED" -> DeviceErrorType.USER_CANCELLED
                "IDEMPOTENCY_CONFLICT" -> DeviceErrorType.IDEMPOTENCY_CONFLICT
                else -> DeviceErrorType.EXECUTION_FAILED
            }
            return RemoteRpcResult.Failure(
                errorType = mappedType,
                safeMessage = SafeErrorSanitizer.sanitize(
                    result.egressMessage,
                    "Remote tool execution did not succeed (status=${result.status}, executionSucceeded=false)."
                ),
                outcomeUncertain = false,
                httpStatus = 200
            )
        }
        if (result.status !in VALID_SUCCESS_TOOL_STATUSES) {
            return protocolInvalidFailure(
                isWrite,
                "contradictory tool result: executionSucceeded=true but status='${result.status}'",
                200
            )
        }
        if (result.replayed != (result.status == "REPLAYED")) {
            return protocolInvalidFailure(
                isWrite,
                "contradictory replay flags: status='${result.status}' vs replayed=${result.replayed}",
                200
            )
        }
        val outObj = result.output
        if (result.egressStatus == EgressStatus.DENIED && outObj != null) {
            return protocolInvalidFailure(
                isWrite,
                "protocol invariant violated: egressStatus=DENIED must have null output",
                200
            )
        }
        if (result.egressStatus == EgressStatus.ALLOWED && outObj == null) {
            return protocolInvalidFailure(
                isWrite,
                "protocol invariant violated: egressStatus=ALLOWED requires non-null JSON output",
                200
            )
        }
        if (expectedOutputSchema != null && result.egressStatus == EgressStatus.ALLOWED && outObj != null) {
            val violations = JsonSchemaValidator.validate(expectedOutputSchema, outObj)
            if (violations.isNotEmpty()) {
                val first = violations.first()
                return protocolInvalidFailure(
                    isWrite,
                    "outputSchema validation failed at ${first.path}: ${first.message}",
                    200
                )
            }
        }
        return null
    }

    suspend fun sendRawBody(
        peer: TrustedPeerDevice,
        rawBodyBytes: ByteArray,
        readTimeoutMs: Int = 5_000
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        val uri = validateHttpsEndpoint(peer.endpointUrl)
        val keyMat = localKeyMaterialProvider()
        val sslContext = MutualTlsConfig.buildClientSslContext(keyMat, peer.certSha256, peer.certPem)
        val url = URL("${uri.toString().trimEnd('/')}${DeviceProtocol.RPC_PATH}")
        val conn = (url.openConnection() as HttpsURLConnection).apply {
            sslSocketFactory = sslContext.socketFactory
            hostnameVerifier = MutualTlsConfig.pinnedPeerHostnameVerifier(peer.certSha256)
            instanceFollowRedirects = false
            requestMethod = "POST"
            doOutput = true
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Connection", "close")
            setFixedLengthStreamingMode(rawBodyBytes.size)
        }
        try {
            conn.outputStream.use { it.write(rawBodyBytes) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val body = stream?.use { readBoundedUtf8(it, maxPayloadBytes) }.orEmpty()
            code to body
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun <T> callRpc(
        peer: TrustedPeerDevice,
        method: String,
        paramsObj: JsonObject,
        resultSerializer: KSerializer<T>,
        isWrite: Boolean,
        readTimeoutMs: Int,
        expectedServerDeviceId: String
    ): RemoteRpcResult<T> {
        val uri = try {
            validateHttpsEndpoint(peer.endpointUrl)
        } catch (e: Exception) {
            return RemoteRpcResult.Failure(
                errorType = DeviceErrorType.INVALID_ARGUMENTS,
                safeMessage = SafeErrorSanitizer.sanitize(e.message, "Invalid peer endpoint URL."),
                preSendFailure = true
            )
        }

        val reqId = "rpc-${UUID.randomUUID().toString().take(12)}"
        val reqObj = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", reqId)
            put("method", method)
            put("params", paramsObj)
        }
        val reqBytes = AapCodec.json.encodeToString(JsonObject.serializer(), reqObj).toByteArray(Charsets.UTF_8)
        if (reqBytes.size > maxPayloadBytes) {
            return RemoteRpcResult.Failure(
                errorType = DeviceErrorType.PAYLOAD_TOO_LARGE,
                safeMessage = "Outbound request exceeds $maxPayloadBytes bytes limit.",
                preSendFailure = true
            )
        }

        val keyMat = localKeyMaterialProvider()
        val sslContext = MutualTlsConfig.buildClientSslContext(keyMat, peer.certSha256, peer.certPem)
        val url = URL("${uri.toString().trimEnd('/')}${DeviceProtocol.RPC_PATH}")

        var requestSent = false
        val httpOutcome: Pair<Int, String> = try {
            withContext(Dispatchers.IO) {
                suspendCancellableCoroutine { cont ->
                    val conn = (url.openConnection() as HttpsURLConnection).apply {
                        sslSocketFactory = sslContext.socketFactory
                        hostnameVerifier = MutualTlsConfig.pinnedPeerHostnameVerifier(peer.certSha256)
                        instanceFollowRedirects = false
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = connectTimeoutMs
                        readTimeout = readTimeoutMs
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                        setRequestProperty("Connection", "close")
                        setFixedLengthStreamingMode(reqBytes.size)
                    }
                    cont.invokeOnCancellation {
                        runCatching { conn.disconnect() }
                    }
                    try {
                        conn.connect()
                        conn.outputStream.use { out ->
                            out.write(reqBytes)
                            out.flush()
                        }
                        requestSent = true
                        val code = conn.responseCode
                        val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
                        val body = stream?.use { readBoundedUtf8(it, maxPayloadBytes + 1) }.orEmpty()
                        if (cont.isActive) cont.resume(code to body)
                    } catch (t: Throwable) {
                        if (cont.isActive) cont.resumeWithException(t)
                    } finally {
                        runCatching { conn.disconnect() }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (ssl: SSLException) {
            val uncertain = isWrite && requestSent
            return RemoteRpcResult.Failure(
                errorType = if (uncertain) DeviceErrorType.OUTCOME_UNKNOWN else DeviceErrorType.DEVICE_NOT_PAIRED,
                safeMessage = if (uncertain) {
                    "TLS connection interrupted after sending write request; remote outcome is OUTCOME_UNKNOWN."
                } else {
                    SafeErrorSanitizer.sanitize("mTLS authentication failed: ${ssl.message}", "mTLS handshake rejected.")
                },
                outcomeUncertain = uncertain,
                preSendFailure = !requestSent
            )
        } catch (timeout: SocketTimeoutException) {
            val uncertain = isWrite && requestSent
            return RemoteRpcResult.Failure(
                errorType = if (uncertain) DeviceErrorType.OUTCOME_UNKNOWN else DeviceErrorType.APP_UNAVAILABLE,
                safeMessage = if (uncertain) {
                    "Network read timed out after sending write request; remote outcome is OUTCOME_UNKNOWN. Retry only with the same operationId."
                } else {
                    "Connection timed out reaching '${peer.deviceName}'."
                },
                outcomeUncertain = uncertain,
                preSendFailure = !requestSent
            )
        } catch (io: IOException) {
            val uncertain = isWrite && requestSent
            return RemoteRpcResult.Failure(
                errorType = if (uncertain) DeviceErrorType.OUTCOME_UNKNOWN else DeviceErrorType.APP_UNAVAILABLE,
                safeMessage = if (uncertain) {
                    "Network disconnected after sending write request; remote outcome is OUTCOME_UNKNOWN. Retry only with the same operationId."
                } else {
                    SafeErrorSanitizer.sanitize("Device '${peer.deviceName}' unreachable: ${io.message}", "Remote device unreachable.")
                },
                outcomeUncertain = uncertain,
                preSendFailure = !requestSent
            )
        }

        val (statusCode, rawBody) = httpOutcome
        if (rawBody.toByteArray(Charsets.UTF_8).size > maxPayloadBytes) {
            return RemoteRpcResult.Failure(
                errorType = if (isWrite) DeviceErrorType.OUTCOME_UNKNOWN else DeviceErrorType.PAYLOAD_TOO_LARGE,
                safeMessage = if (isWrite) {
                    "Response exceeded size limit after write dispatch; outcome is OUTCOME_UNKNOWN."
                } else {
                    "Remote response exceeded $maxPayloadBytes bytes limit."
                },
                outcomeUncertain = isWrite,
                httpStatus = statusCode
            )
        }

        if (statusCode in 300..399) {
            return RemoteRpcResult.Failure(
                errorType = if (isWrite) DeviceErrorType.OUTCOME_UNKNOWN else DeviceErrorType.PROTOCOL_RESPONSE_INVALID,
                safeMessage = "HTTP redirects are prohibited for device RPC (HTTP $statusCode).",
                outcomeUncertain = isWrite,
                httpStatus = statusCode
            )
        }

        val envObj = try {
            AapCodec.json.parseToJsonElement(rawBody) as? JsonObject
                ?: throw IllegalArgumentException("Not a JSON object")
        } catch (_: Exception) {
            return RemoteRpcResult.Failure(
                errorType = if (isWrite) DeviceErrorType.OUTCOME_UNKNOWN else DeviceErrorType.PROTOCOL_RESPONSE_INVALID,
                safeMessage = if (isWrite) {
                    "Malformed JSON-RPC response after write dispatch; outcome is OUTCOME_UNKNOWN."
                } else {
                    "Remote device returned malformed JSON-RPC response (HTTP $statusCode)."
                },
                outcomeUncertain = isWrite,
                httpStatus = statusCode
            )
        }

        val rpcVersion = (envObj["jsonrpc"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (rpcVersion != "2.0") {
            return RemoteRpcResult.Failure(
                errorType = if (isWrite) DeviceErrorType.OUTCOME_UNKNOWN else DeviceErrorType.PROTOCOL_RESPONSE_INVALID,
                safeMessage = "Invalid JSON-RPC version in response.",
                outcomeUncertain = isWrite,
                httpStatus = statusCode
            )
        }

        val hasResult = envObj.containsKey("result")
        val hasError = envObj.containsKey("error")
        if (hasResult == hasError) {
            return RemoteRpcResult.Failure(
                errorType = if (isWrite) DeviceErrorType.OUTCOME_UNKNOWN else DeviceErrorType.PROTOCOL_RESPONSE_INVALID,
                safeMessage = "Invalid JSON-RPC response (must contain exactly one of result or error).",
                outcomeUncertain = isWrite,
                httpStatus = statusCode
            )
        }

        val idElem = envObj["id"]
        val respIdStr = (idElem as? JsonPrimitive)?.takeIf { it.isString }?.content
        val idIsNull = idElem is JsonNull

        if (hasError) {
            val errObj = envObj["error"] as? JsonObject
                ?: return protocolInvalidFailure(isWrite, "Error response 'error' field must be an object.", statusCode)
            val errCode = AapJsonNumbers.parseStrictInt(errObj["code"])
                ?: return protocolInvalidFailure(isWrite, "Error response missing strict integer 'code'.", statusCode)
            val errMsg = (errObj["message"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return protocolInvalidFailure(isWrite, "Error response missing string 'message'.", statusCode)
            val errData = errObj["data"] as? JsonObject
                ?: return protocolInvalidFailure(isWrite, "Error response missing object 'data'.", statusCode)
            val errTypeStr = (errData["errorType"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return protocolInvalidFailure(isWrite, "Error response missing string 'data.errorType'.", statusCode)
            val mappedType = DeviceErrorType.fromNameOrNull(errTypeStr)
                ?: return protocolInvalidFailure(isWrite, "Error response contains unknown errorType '$errTypeStr'.", statusCode)
            if (errCode != mappedType.code) {
                return protocolInvalidFailure(
                    isWrite,
                    "Error code $errCode contradicts errorType '${mappedType.name}' (expected ${mappedType.code}).",
                    statusCode
                )
            }

            // Phase 3.1 Section 4: Strictly verify ERROR response ID matches reqId!
            val allowNullErrorId = idIsNull && mappedType in NULL_ID_ALLOWED_ERRORS
            if (!allowNullErrorId && respIdStr != reqId) {
                return protocolInvalidFailure(
                    isWrite,
                    "Error response ID mismatch (expected=$reqId, actual=${idElem ?: "missing"}).",
                    statusCode
                )
            }

            val detailsObj = errData["details"] as? JsonObject
            val detailsUnknown = detailsObj?.get("outcomeUnknown")?.jsonPrimitive?.booleanOrNull == true
            val uncertain = mappedType == DeviceErrorType.OUTCOME_UNKNOWN ||
                (isWrite && mappedType == DeviceErrorType.EXECUTION_TIMEOUT) ||
                detailsUnknown
            return RemoteRpcResult.Failure(
                errorType = mappedType,
                safeMessage = SafeErrorSanitizer.sanitize(errMsg, "Remote error (${mappedType.name})."),
                outcomeUncertain = uncertain,
                httpStatus = statusCode
            )
        }

        // Phase 3.8 Section 3.2 Problem C: Non-2xx HTTP status can NEVER carry a trusted success result!
        if (statusCode !in 200..299) {
            return protocolInvalidFailure(
                isWrite,
                "Non-2xx HTTP status ($statusCode) returned a JSON-RPC result payload; refusing to treat as success.",
                statusCode
            )
        }

        // Success response MUST match exact reqId
        if (respIdStr != reqId) {
            return protocolInvalidFailure(isWrite, "JSON-RPC response ID mismatch (expected=$reqId, actual=$respIdStr).", statusCode)
        }

        val resultObj = envObj["result"] as? JsonObject
            ?: return protocolInvalidFailure(isWrite, "JSON-RPC response 'result' must be a JSON object.", statusCode)

        val returnedProtoVer = (resultObj["protocolVersion"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (returnedProtoVer != DeviceProtocol.PROTOCOL_VERSION) {
            return protocolInvalidFailure(
                isWrite,
                "Remote response protocolVersion mismatch (expected=${DeviceProtocol.PROTOCOL_VERSION}, actual=$returnedProtoVer).",
                statusCode
            )
        }

        val returnedDevId = (resultObj["deviceId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (returnedDevId != expectedServerDeviceId) {
            return RemoteRpcResult.Failure(
                errorType = if (isWrite) DeviceErrorType.OUTCOME_UNKNOWN else DeviceErrorType.DEVICE_IDENTITY_MISMATCH,
                safeMessage = "Remote response deviceId '$returnedDevId' did not match pinned peer '$expectedServerDeviceId'.",
                outcomeUncertain = isWrite,
                httpStatus = statusCode
            )
        }

        val decoded = try {
            AapCodec.json.decodeFromJsonElement(resultSerializer, resultObj)
        } catch (_: Exception) {
            return protocolInvalidFailure(isWrite, "Failed to decode remote JSON-RPC result payload.", statusCode)
        }

        return RemoteRpcResult.Success(decoded)
    }

    private fun protocolInvalidFailure(isWrite: Boolean, detail: String, httpStatus: Int?): RemoteRpcResult.Failure =
        RemoteRpcResult.Failure(
            errorType = if (isWrite) DeviceErrorType.OUTCOME_UNKNOWN else DeviceErrorType.PROTOCOL_RESPONSE_INVALID,
            safeMessage = if (isWrite) {
                "Untrusted/invalid response after write dispatch ($detail); outcome is OUTCOME_UNKNOWN."
            } else {
                "Invalid remote protocol response: $detail"
            },
            outcomeUncertain = isWrite,
            httpStatus = httpStatus
        )

    private fun validateHttpsEndpoint(endpointUrl: String): URI {
        val uri = URI(endpointUrl.trim())
        require(uri.scheme?.equals("https", ignoreCase = true) == true) {
            "Plaintext HTTP is prohibited for device communication; https:// is required."
        }
        require(!uri.host.isNullOrBlank()) { "Endpoint missing host." }
        return uri
    }

    private fun readBoundedUtf8(input: java.io.InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            val allowed = (maxBytes - total).coerceAtLeast(0)
            if (allowed > 0) {
                out.write(buf, 0, minOf(n, allowed))
                total += minOf(n, allowed)
            }
            if (total >= maxBytes) break
        }
        return out.toString(Charsets.UTF_8.name())
    }

    companion object {
        private val VALID_SUCCESS_TOOL_STATUSES = setOf("SUCCESS", "REPLAYED")
        private val NULL_ID_ALLOWED_ERRORS = setOf(
            DeviceErrorType.PARSE_ERROR,
            DeviceErrorType.INVALID_REQUEST,
            DeviceErrorType.PAYLOAD_TOO_LARGE,
            DeviceErrorType.DEVICE_NOT_PAIRED,
            DeviceErrorType.RATE_LIMIT_EXCEEDED,
            DeviceErrorType.SERVER_STOPPED
        )
    }
}
