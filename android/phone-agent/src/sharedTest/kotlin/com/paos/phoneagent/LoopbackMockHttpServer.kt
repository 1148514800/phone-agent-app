package com.paos.phoneagent

import java.io.BufferedInputStream
import java.util.concurrent.atomic.AtomicInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class CapturedHttpRequest(
    val requestLine: String,
    val headers: Map<String, String>,
    val body: String
)

/**
 * Lightweight, zero-dependency loopback HTTP/1.1 mock server for JVM and Android tests.
 * Binds strictly to 127.0.0.1 on an ephemeral port so real OpenAiCompatibleModelProvider HTTP
 * requests can be tested end-to-end on the Android emulator without external network dependencies.
 */
class LoopbackMockHttpServer(
    private val handler: (CapturedHttpRequest) -> Pair<Int, String>
) : AutoCloseable {
    private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val executor = Executors.newCachedThreadPool()
    private val running = AtomicBoolean(true)

    val capturedRequests = CopyOnWriteArrayList<CapturedHttpRequest>()
    val baseUrl: String get() = "http://127.0.0.1:${serverSocket.localPort}/v1"

    init {
        executor.execute {
            while (running.get()) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                executor.execute {
                    client.use { socket ->
                        try {
                            socket.soTimeout = 5_000
                            val input = BufferedInputStream(socket.getInputStream())
                            val headerBytes = readUntilCrlfCrlf(input) ?: return@use
                            val headerText = String(headerBytes, Charsets.UTF_8)
                            val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
                            if (lines.isEmpty()) return@use
                            val requestLine = lines.first()
                            val headers = mutableMapOf<String, String>()
                            for (line in lines.drop(1)) {
                                val idx = line.indexOf(':')
                                if (idx > 0) {
                                    headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                                }
                            }
                            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                            val bodyBuf = ByteArray(contentLength)
                            java.io.DataInputStream(input).readFully(bodyBuf)
                            val req = CapturedHttpRequest(
                                requestLine = requestLine,
                                headers = headers,
                                body = String(bodyBuf, Charsets.UTF_8)
                            )
                            capturedRequests.add(req)
                            val (status, respBody) = handler(req)
                            val respBytes = respBody.toByteArray(Charsets.UTF_8)
                            val statusText = when (status) {
                                200 -> "OK"
                                401 -> "Unauthorized"
                                else -> "Error"
                            }
                            val out = socket.getOutputStream()
                            val contentType = if (respBody.trimStart().startsWith("data:")) {
                                "text/event-stream; charset=utf-8"
                            } else {
                                "application/json"
                            }
                            val respHeaders = "HTTP/1.1 $status $statusText\r\n" +
                                "Content-Type: $contentType\r\n" +
                                "Content-Length: ${respBytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            out.write(respHeaders.toByteArray(Charsets.UTF_8))
                            out.write(respBytes)
                            out.flush()
                        } catch (_: Exception) {
                            // Socket closed cleanly
                        }
                    }
                }
            }
        }
    }

    private fun readUntilCrlfCrlf(input: BufferedInputStream): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toByteArray()
            out.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) return out.toByteArray() else if (b == '\r'.code) 1 else 0
                else -> 0
            }
        }
    }

    override fun close() {
        running.set(false)
        runCatching { serverSocket.close() }
        executor.shutdownNow()
    }
}

/** Real HTTP, with UTF-8 decoding after HTTP framing. Responses are numbered from one. */
internal class LoopbackModelServer(
    respond: (Int, String) -> Pair<Int, String> = { _, _ ->
        200 to """{"id":"c1","choices":[{"index":0,"message":{"role":"assistant","content":"OK"},"finish_reason":"stop"}]}"""
    }
) : AutoCloseable {
    constructor(responses: List<String>) : this({ turn, _ -> 200 to responses.getOrElse(turn - 1) { responses.last() } })

    val hits = AtomicInteger()
    private val server = LoopbackMockHttpServer { respond(hits.incrementAndGet(), it.body) }
    val capturedBodies get() = server.capturedRequests.map { it.body }
    val authHeaders get() = server.capturedRequests.mapNotNull { it.headers["authorization"] }
    val baseUrl get() = server.baseUrl

    fun containsMarkerAnywhere(marker: String) = capturedBodies.any { marker in it }
    override fun close() = server.close()
}
