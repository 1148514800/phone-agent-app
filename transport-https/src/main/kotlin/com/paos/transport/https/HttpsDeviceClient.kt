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
import com.paos.network.TrustedPeerDevice
import com.paos.protocol.AapCodec
import com.paos.protocol.AapResponseEnvelope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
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
 * Mutual TLS (mTLS) HTTPS JSON-RPC 2.0 client (Phase 3 Sections 7, 8, 14).
 *
 * Security & Reliability guarantees:
 * - Enforces `https://` strictly (never plaintext HTTP).
 * - Uses per-connection pinned-certificate `SSLContext` + per-connection `HostnameVerifier` (zero global overrides).
 * - `instanceFollowRedirects = false` (never forwards device client certs or private data on HTTP redirects).
 * - Strictly distinguishes pre-send failures (TLS reject / connection refused) from post-send failures
 *   (read timeout / socket closed mid-response / malformed JSON-RPC -> `outcomeUncertain = true` for writes!).
 * - Supports coroutine cancellation by calling `conn.disconnect()` immediately.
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
        return callRpc(
            peer = peer,
            method = DeviceProtocol.METHOD_DEVICE_TOOLS_LIST,
            paramsObj = AapCodec.json.encodeToJsonElement(DeviceToolsListParams.serializer(), params).jsonObject,
            resultSerializer = DeviceToolsListResult.serializer(),
            isWrite = false,
            readTimeoutMs = timeoutMs,
            expectedServerDeviceId = peer.deviceId
        )
    }

    suspend fun callTool(
        peer: TrustedPeerDevice,
        appId: String,
        toolName: String,
        arguments: JsonObject,
        operationId: String? = null,
        isWrite: Boolean = false,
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
        return callRpc(
            peer = peer,
            method = DeviceProtocol.METHOD_DEVICE_TOOLS_CALL,
            paramsObj = AapCodec.json.encodeToJsonElement(DeviceToolCallParams.serializer(), params).jsonObject,
            resultSerializer = DeviceToolCallResult.serializer(),
            isWrite = isWrite,
            readTimeoutMs = readTimeoutMs,
            expectedServerDeviceId = peer.deviceId
        )
    }

    /**
     * Sends raw bytes directly to the peer's RPC endpoint (useful for negative integration tests such as oversized bodies).
     */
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
                errorType = DeviceErrorType.EXECUTION_FAILED,
                safeMessage = "HTTP redirects are prohibited for device RPC (HTTP $statusCode).",
                httpStatus = statusCode
            )
        }

        val envObj = try {
            AapCodec.json.parseToJsonElement(rawBody) as? JsonObject
                ?: throw IllegalArgumentException("Not a JSON object")
        } catch (_: Exception) {
            return RemoteRpcResult.Failure(
                errorType = if (isWrite) DeviceErrorType.OUTCOME_UNKNOWN else DeviceErrorType.EXECUTION_FAILED,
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
                errorType = if (isWrite) DeviceErrorType.OUTCOME_UNKNOWN else DeviceErrorType.EXECUTION_FAILED,
                safeMessage = "Invalid JSON-RPC version in response.",
                outcomeUncertain = isWrite,
                httpStatus = statusCode
            )
        }

        // Strict JSON-RPC 2.0 validation: mutual exclusion + matching request ID
        val hasResult = envObj.containsKey("result")
        val hasError = envObj.containsKey("error")
        if (hasResult == hasError) {
            return RemoteRpcResult.Failure(
                errorType = if (isWrite) DeviceErrorType.OUTCOME_UNKNOWN else DeviceErrorType.EXECUTION_FAILED,
                safeMessage = "Invalid JSON-RPC response (must contain exactly one of result or error).",
                outcomeUncertain = isWrite,
                httpStatus = statusCode
            )
        }
        val respId = (envObj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (hasResult && respId != reqId) {
            return RemoteRpcResult.Failure(
                errorType = if (isWrite) DeviceErrorType.OUTCOME_UNKNOWN else DeviceErrorType.EXECUTION_FAILED,
                safeMessage = "JSON-RPC response ID mismatch (expected=$reqId, actual=$respId).",
                outcomeUncertain = isWrite,
                httpStatus = statusCode
            )
        }

        if (hasError) {
            val errObj = envObj["error"] as? JsonObject
            val errData = errObj?.get("data") as? JsonObject
            val errTypeStr = (errData?.get("errorType") as? JsonPrimitive)?.takeIf { it.isString }?.content
            val errMsg = (errObj?.get("message") as? JsonPrimitive)?.takeIf { it.isString }?.content
            val detailsObj = errData?.get("details") as? JsonObject
            val mappedType = DeviceErrorType.fromNameOrNull(errTypeStr) ?: DeviceErrorType.EXECUTION_FAILED
            val detailsUnknown = detailsObj?.get("outcomeUnknown")?.jsonPrimitive?.booleanOrNull == true
            val uncertain = mappedType == DeviceErrorType.OUTCOME_UNKNOWN || detailsUnknown
            return RemoteRpcResult.Failure(
                errorType = mappedType,
                safeMessage = SafeErrorSanitizer.sanitize(errMsg, "Remote error (${mappedType.name})."),
                outcomeUncertain = uncertain,
                httpStatus = statusCode
            )
        }

        // Verify returned deviceId matches expected peer deviceId
        val resultObj = envObj["result"] as? JsonObject
            ?: return RemoteRpcResult.Failure(
                errorType = if (isWrite) DeviceErrorType.OUTCOME_UNKNOWN else DeviceErrorType.EXECUTION_FAILED,
                safeMessage = "JSON-RPC response 'result' must be a JSON object.",
                outcomeUncertain = isWrite,
                httpStatus = statusCode
            )
        val returnedDevId = (resultObj["deviceId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (returnedDevId != null && returnedDevId != expectedServerDeviceId) {
            return RemoteRpcResult.Failure(
                errorType = DeviceErrorType.DEVICE_IDENTITY_MISMATCH,
                safeMessage = "Remote response deviceId '$returnedDevId' did not match pinned peer '$expectedServerDeviceId'."
            )
        }

        val decoded = try {
            AapCodec.json.decodeFromJsonElement(resultSerializer, resultObj)
        } catch (_: Exception) {
            return RemoteRpcResult.Failure(
                errorType = if (isWrite) DeviceErrorType.OUTCOME_UNKNOWN else DeviceErrorType.EXECUTION_FAILED,
                safeMessage = if (isWrite) {
                    "Failed to decode write response; outcome is OUTCOME_UNKNOWN."
                } else {
                    "Failed to decode remote JSON-RPC result."
                },
                outcomeUncertain = isWrite,
                httpStatus = statusCode
            )
        }

        return RemoteRpcResult.Success(decoded)
    }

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
}
