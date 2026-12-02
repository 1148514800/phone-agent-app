package com.paos.transport.https

import com.paos.agent.core.SafeErrorSanitizer
import com.paos.network.DeviceCertificateGenerator
import com.paos.network.DeviceDescribeResult
import com.paos.network.DeviceErrorType
import com.paos.network.DeviceKeyMaterial
import com.paos.network.DeviceProtocol
import com.paos.network.DeviceToolCallParams
import com.paos.network.DeviceToolCallResult
import com.paos.network.DeviceToolsListParams
import com.paos.network.DeviceToolsListResult
import com.paos.network.DeviceAppsListResult
import com.paos.network.DeviceTrustStore
import com.paos.network.TrustedPeerDevice
import com.paos.protocol.AapCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * Pure Kotlin/JVM + Android compatible Mutual TLS (mTLS) HTTPS JSON-RPC 2.0 server (Phase 3 & Phase 3.1).
 *
 * Phase 3.1 Hardening:
 * - Active client-disconnect monitor while processing `device/tools/call`: because every HTTP/1.1 request
 *   strictly uses `Connection: close`, any EOF/IOException on `socket.inputStream` after reading the request body
 *   signals client disconnection and IMMEDIATELY cancels the in-flight RPC coroutine before undispatched writes execute!
 * - `stop()` invokes `onServerStopping` to cancel all pending undispatched remote approvals immediately.
 */
class HttpsDeviceServer(
    private val keyMaterial: DeviceKeyMaterial,
    private val trustStore: DeviceTrustStore,
    private val backend: DeviceRpcBackend,
    private val maxConcurrentConnections: Int = 8,
    private val maxRequestsPerMinutePerPeer: Int = 60,
    private val maxPayloadBytes: Int = DeviceProtocol.MAX_PAYLOAD_BYTES,
    private val socketReadTimeoutMs: Int = 15_000,
    private val onServerStopping: (() -> Unit)? = null,
    /** Test-only hook: if returns true, drops the socket BEFORE sending the HTTP response after execution! */
    @Volatile var dropResponseAfterExecutionForTest: ((method: String, peerDeviceId: String) -> Boolean)? = null
) {
    private val running = AtomicBoolean(false)
    private val concurrencySemaphore = Semaphore(maxConcurrentConnections)
    private val rateBuckets = ConcurrentHashMap<String, ArrayDeque<Long>>()

    @Volatile
    private var serverSocket: SSLServerSocket? = null

    @Volatile
    private var serverScope: CoroutineScope? = null

    @Volatile
    var boundHost: String = "127.0.0.1"
        private set

    @Volatile
    var boundPort: Int = -1
        private set

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    @Synchronized
    fun start(bindHost: String = "127.0.0.1", port: Int = 0): Int {
        if (running.get()) return boundPort
        val host = bindHost.trim().ifBlank { "127.0.0.1" }
        val sslContext = MutualTlsConfig.buildServerSslContext(keyMaterial, trustStore)
        val factory = sslContext.serverSocketFactory
        val bindAddr = InetAddress.getByName(host)
        val sock = factory.createServerSocket(port, 16, bindAddr) as SSLServerSocket
        sock.enabledProtocols = MutualTlsConfig.filterSecureTlsProtocols(sock.supportedProtocols)
        sock.needClientAuth = true

        serverSocket = sock
        boundHost = host
        boundPort = sock.localPort
        running.set(true)
        _isRunning.value = true

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        serverScope = scope

        scope.launch {
            acceptLoop(sock, scope)
        }
        return boundPort
    }

    @Synchronized
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        _isRunning.value = false
        runCatching { onServerStopping?.invoke() }
        runCatching { serverSocket?.close() }
        serverSocket = null
        boundPort = -1
        serverScope?.cancel(CancellationException("HTTPS device server stopped"))
        serverScope = null
        rateBuckets.clear()
    }

    fun endpointUrl(hostOverride: String? = null): String {
        val h = (hostOverride ?: boundHost).trim()
        val formattedHost = if (h.contains(':') && !h.startsWith("[")) "[$h]" else h
        return "https://$formattedHost:$boundPort"
    }

    private fun acceptLoop(sock: SSLServerSocket, scope: CoroutineScope) {
        while (running.get() && !sock.isClosed) {
            val client = try {
                sock.accept() as SSLSocket
            } catch (_: SocketException) {
                break
            } catch (_: IOException) {
                if (!running.get()) break else continue
            }

            if (!concurrencySemaphore.tryAcquire()) {
                runCatching { client.close() }
                continue
            }

            scope.launch {
                try {
                    handleConnection(client, scope)
                } finally {
                    runCatching { client.close() }
                    concurrencySemaphore.release()
                }
            }
        }
    }

    private suspend fun handleConnection(socket: SSLSocket, scope: CoroutineScope) {
        socket.soTimeout = socketReadTimeoutMs
        socket.enabledProtocols = MutualTlsConfig.filterSecureTlsProtocols(socket.supportedProtocols)
        socket.needClientAuth = true

        try {
            socket.startHandshake()
        } catch (e: Exception) {
            System.err.println("[HttpsDeviceServer] mTLS handshake failed: ${e::class.simpleName}: ${SafeErrorSanitizer.sanitize(e.message, "handshake error")}")
            return
        }

        val peerCert = runCatching { socket.session.peerCertificates.firstOrNull() as? X509Certificate }.getOrNull()
            ?: return
        val peerFp = DeviceCertificateGenerator.sha256Fingerprint(peerCert)
        val peer = trustStore.findByCertSha256(peerFp)
        if (peer == null) {
            writeHttpJsonResponse(
                socket,
                403,
                "Forbidden",
                encodeErrorEnvelope(JsonNull, DeviceErrorType.DEVICE_NOT_PAIRED, "Device is not paired or has been revoked.")
            )
            return
        }

        if (!allowRateLimit(peer.deviceId)) {
            writeHttpJsonResponse(
                socket,
                429,
                "Too Many Requests",
                encodeErrorEnvelope(JsonNull, DeviceErrorType.RATE_LIMIT_EXCEEDED, "Rate limit exceeded for device.")
            )
            return
        }

        val input = BufferedInputStream(socket.inputStream)
        val requestLine = readAsciiLine(input, maxBytes = 2048) ?: return
        val parts = requestLine.split(" ")
        if (parts.size < 2) {
            writeHttpJsonResponse(socket, 400, "Bad Request", encodeErrorEnvelope(JsonNull, DeviceErrorType.INVALID_ARGUMENTS, "Malformed HTTP request line."))
            return
        }
        val method = parts[0]
        val path = parts[1].substringBefore("?")

        var contentLength = -1
        var headerLines = 0
        while (true) {
            val line = readAsciiLine(input, maxBytes = 4096) ?: return
            if (line.isEmpty()) break
            headerLines++
            if (headerLines > 64) {
                writeHttpJsonResponse(socket, 400, "Bad Request", encodeErrorEnvelope(JsonNull, DeviceErrorType.INVALID_ARGUMENTS, "Too many HTTP headers."))
                return
            }
            val colon = line.indexOf(':')
            if (colon > 0) {
                val name = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                if (name == "content-length") {
                    contentLength = value.toIntOrNull() ?: -1
                }
            }
        }

        if (method != "POST" || path != DeviceProtocol.RPC_PATH) {
            writeHttpJsonResponse(socket, 404, "Not Found", encodeErrorEnvelope(JsonNull, DeviceErrorType.INVALID_ARGUMENTS, "Unsupported endpoint; use POST ${DeviceProtocol.RPC_PATH}."))
            return
        }

        if (contentLength < 0) {
            writeHttpJsonResponse(socket, 411, "Length Required", encodeErrorEnvelope(JsonNull, DeviceErrorType.INVALID_ARGUMENTS, "Content-Length header is required."))
            return
        }
        if (contentLength > maxPayloadBytes) {
            writeHttpJsonResponse(
                socket,
                413,
                "Payload Too Large",
                encodeErrorEnvelope(JsonNull, DeviceErrorType.PAYLOAD_TOO_LARGE, "Request body exceeds $maxPayloadBytes bytes limit.")
            )
            return
        }

        val bodyBytes = ByteArray(contentLength)
        var readTotal = 0
        while (readTotal < contentLength) {
            val n = input.read(bodyBytes, readTotal, contentLength - readTotal)
            if (n < 0) return
            readTotal += n
        }

        // Re-check live trust right before processing RPC
        val livePeer = trustStore.findByCertSha256(peerFp)
        if (livePeer == null || !running.get()) {
            val errType = if (!running.get()) DeviceErrorType.SERVER_STOPPED else DeviceErrorType.DEVICE_NOT_PAIRED
            writeHttpJsonResponse(
                socket,
                403,
                "Forbidden",
                encodeErrorEnvelope(JsonNull, errType, "Peer trust revoked or server stopped.")
            )
            return
        }

        // Ephemeral telemetry update ONLY (NEVER touches trusted-devices.json on disk!)
        trustStore.recordConnectionStatus(livePeer.deviceId, "ONLINE")

        val bodyText = bodyBytes.toString(Charsets.UTF_8)
        val connectionAlive = AtomicBoolean(true)
        val isAliveCheck = { connectionAlive.get() && running.get() && !socket.isClosed }

        val rpcDeferred = scope.async {
            processJsonRpc(livePeer, bodyText, isAliveCheck)
        }

        // Active disconnect watcher: detects TCP FIN/RST while waiting for user approval!
        val monitorJob = scope.launch {
            runCatching { socket.soTimeout = 150 }
            while (isActive && rpcDeferred.isActive) {
                if (!running.get() || socket.isClosed || socket.isInputShutdown || socket.isOutputShutdown) {
                    connectionAlive.set(false)
                    rpcDeferred.cancel(CancellationException("Client disconnected"))
                    break
                }
                try {
                    val b = input.read()
                    if (b == -1) {
                        // Peer closed its output / disconnected TCP while awaiting response!
                        connectionAlive.set(false)
                        rpcDeferred.cancel(CancellationException("Client disconnected (EOF)"))
                        break
                    }
                } catch (_: SocketTimeoutException) {
                    // Expected on live idle socket waiting for server response; keep polling
                } catch (_: IOException) {
                    connectionAlive.set(false)
                    rpcDeferred.cancel(CancellationException("Client disconnected (IO)"))
                    break
                }
            }
        }

        val (rpcMethod, responseJson) = try {
            rpcDeferred.await()
        } catch (_: CancellationException) {
            monitorJob.cancel()
            return
        } finally {
            monitorJob.cancel()
        }

        val shouldDrop = dropResponseAfterExecutionForTest?.invoke(rpcMethod ?: "", livePeer.deviceId) == true
        if (shouldDrop) {
            runCatching { socket.close() }
            return
        }

        val responseBytes = responseJson.toByteArray(Charsets.UTF_8)
        if (responseBytes.size > maxPayloadBytes) {
            val oversizedErr = encodeErrorEnvelope(
                JsonNull,
                DeviceErrorType.PAYLOAD_TOO_LARGE,
                "Response payload exceeded $maxPayloadBytes bytes limit."
            )
            writeHttpJsonResponse(socket, 200, "OK", oversizedErr)
            return
        }

        writeHttpJsonResponse(socket, 200, "OK", responseJson)
    }

    private suspend fun processJsonRpc(
        peer: TrustedPeerDevice,
        rawJson: String,
        isConnectionAlive: () -> Boolean
    ): Pair<String?, String> {
        val rootElem: JsonElement = try {
            AapCodec.json.parseToJsonElement(rawJson)
        } catch (_: Exception) {
            return null to encodeErrorEnvelope(JsonNull, DeviceErrorType.PARSE_ERROR, "Malformed JSON payload.")
        }

        if (rootElem is JsonArray || rootElem !is JsonObject) {
            return null to encodeErrorEnvelope(JsonNull, DeviceErrorType.INVALID_REQUEST, "JSON-RPC batch and non-object requests are rejected.")
        }

        val jsonrpc = (rootElem["jsonrpc"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val idElem = rootElem["id"]
        val method = (rootElem["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val paramsObj = rootElem["params"] as? JsonObject ?: JsonObject(emptyMap())

        if (jsonrpc != "2.0" || idElem == null || idElem is JsonNull || method.isNullOrBlank()) {
            return method to encodeErrorEnvelope(idElem ?: JsonNull, DeviceErrorType.INVALID_REQUEST, "Invalid JSON-RPC 2.0 request envelope.")
        }

        val claimedId = (paramsObj["claimedDeviceId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (!claimedId.isNullOrBlank() && claimedId != peer.deviceId) {
            return method to encodeErrorEnvelope(
                idElem,
                DeviceErrorType.DEVICE_IDENTITY_MISMATCH,
                "Claimed deviceId does not match authenticated mTLS peer certificate."
            )
        }

        val protocolVersion = (paramsObj["protocolVersion"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: DeviceProtocol.PROTOCOL_VERSION
        if (protocolVersion != DeviceProtocol.PROTOCOL_VERSION) {
            return method to encodeErrorEnvelope(
                idElem,
                DeviceErrorType.UNSUPPORTED_PROTOCOL_VERSION,
                "Unsupported protocolVersion '$protocolVersion'; expected '${DeviceProtocol.PROTOCOL_VERSION}'."
            )
        }

        return when (method) {
            DeviceProtocol.METHOD_DEVICE_DESCRIBE -> {
                val res = backend.describeLocalDevice()
                method to encodeSuccessEnvelope(idElem, AapCodec.json.encodeToJsonElement(DeviceDescribeResult.serializer(), res).jsonObject)
            }
            DeviceProtocol.METHOD_DEVICE_APPS_LIST -> {
                val apps = backend.listAppsForPeer(peer)
                val res = DeviceAppsListResult(
                    protocolVersion = DeviceProtocol.PROTOCOL_VERSION,
                    deviceId = backend.describeLocalDevice().deviceId,
                    apps = apps
                )
                method to encodeSuccessEnvelope(idElem, AapCodec.json.encodeToJsonElement(DeviceAppsListResult.serializer(), res).jsonObject)
            }
            DeviceProtocol.METHOD_DEVICE_TOOLS_LIST -> {
                val parsed = runCatching {
                    AapCodec.json.decodeFromJsonElement(DeviceToolsListParams.serializer(), paramsObj)
                }.getOrNull()
                    ?: return method to encodeErrorEnvelope(idElem, DeviceErrorType.INVALID_ARGUMENTS, "Invalid device/tools/list params.")
                val res = backend.listToolsForPeer(peer, parsed.appId)
                    ?: return method to encodeErrorEnvelope(idElem, DeviceErrorType.APP_UNAVAILABLE, "App '${parsed.appId}' is not available.")
                method to encodeSuccessEnvelope(idElem, AapCodec.json.encodeToJsonElement(DeviceToolsListResult.serializer(), res).jsonObject)
            }
            DeviceProtocol.METHOD_DEVICE_TOOLS_CALL -> {
                val parsed = runCatching {
                    AapCodec.json.decodeFromJsonElement(DeviceToolCallParams.serializer(), paramsObj)
                }.getOrNull()
                    ?: return method to encodeErrorEnvelope(idElem, DeviceErrorType.INVALID_ARGUMENTS, "Invalid device/tools/call params.")

                when (val callOutcome = backend.callToolForPeer(peer, parsed, isConnectionAlive)) {
                    is DeviceRpcCallOutcome.Success -> {
                        method to encodeSuccessEnvelope(
                            idElem,
                            AapCodec.json.encodeToJsonElement(DeviceToolCallResult.serializer(), callOutcome.result).jsonObject
                        )
                    }
                    is DeviceRpcCallOutcome.Error -> {
                        method to encodeErrorEnvelope(
                            idElem,
                            callOutcome.errorType,
                            callOutcome.message,
                            outcomeUncertain = callOutcome.outcomeUncertain
                        )
                    }
                }
            }
            else -> {
                method to encodeErrorEnvelope(idElem, DeviceErrorType.METHOD_NOT_FOUND, "Unknown method '$method'.")
            }
        }
    }

    private fun encodeSuccessEnvelope(id: JsonElement, result: JsonObject): String {
        val obj = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        }
        return AapCodec.json.encodeToString(JsonObject.serializer(), obj)
    }

    private fun encodeErrorEnvelope(
        id: JsonElement,
        errorType: DeviceErrorType,
        message: String,
        outcomeUncertain: Boolean = false
    ): String {
        val safeMsg = SafeErrorSanitizer.sanitize(message)
        val obj = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("error", buildJsonObject {
                put("code", errorType.code)
                put("message", safeMsg)
                put("data", buildJsonObject {
                    put("errorType", errorType.name)
                    put("retryable", outcomeUncertain || errorType == DeviceErrorType.RATE_LIMIT_EXCEEDED)
                    put("details", buildJsonObject {
                        if (outcomeUncertain) put("outcomeUnknown", true)
                    })
                })
            })
        }
        return AapCodec.json.encodeToString(JsonObject.serializer(), obj)
    }

    private fun allowRateLimit(peerDeviceId: String): Boolean {
        val now = System.currentTimeMillis()
        val cutoff = now - 60_000L
        val bucket = rateBuckets.computeIfAbsent(peerDeviceId) { ArrayDeque() }
        synchronized(bucket) {
            while (bucket.isNotEmpty() && bucket.first() < cutoff) {
                bucket.removeFirst()
            }
            if (bucket.size >= maxRequestsPerMinutePerPeer) {
                return false
            }
            bucket.addLast(now)
            return true
        }
    }

    private fun readAsciiLine(input: BufferedInputStream, maxBytes: Int): String? {
        val buf = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            if (b == '\n'.code) {
                val raw = buf.toByteArray()
                val len = if (prev == '\r'.code && raw.isNotEmpty()) raw.size - 1 else raw.size
                return String(raw, 0, len, Charsets.ISO_8859_1)
            }
            if (buf.size() >= maxBytes) return null
            buf.write(b)
            prev = b
        }
    }

    private fun writeHttpJsonResponse(socket: SSLSocket, statusCode: Int, reason: String, bodyJson: String) {
        val bodyBytes = bodyJson.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 ").append(statusCode).append(' ').append(reason).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }.toByteArray(Charsets.ISO_8859_1)
        runCatching {
            val out = socket.outputStream
            out.write(headers)
            out.write(bodyBytes)
            out.flush()
        }
    }
}
