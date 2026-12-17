package com.paos.camera.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.CancellationException

/**
 * Standalone OpenAI-compatible Multimodal Chat Completions client for PAOS AI Camera (Phase 0.3).
 *
 * Security & Reliability guarantees:
 * - Requires HTTPS for all remote endpoints; allows HTTP strictly for `127.0.0.1` / `localhost`
 *   only when [allowLoopbackHttp] is enabled (tests/local loopback).
 * - Disables HTTP redirects (`instanceFollowRedirects = false`) to prevent API key leakage.
 * - Uses HTTP/1.1 Keep-Alive connection reuse with bounded connect/read timeouts.
 * - NEVER performs automatic upload retries — each call performs at most 1 network request.
 * - Hooks `HttpURLConnection.disconnect()` onto [CancelSignal] for immediate cancellation.
 * - NEVER includes API keys or raw image data in exception messages or return values.
 */
class OpenAiMultimodalPhotographyProvider(
    private val allowLoopbackHttp: Boolean = false
) : MultimodalPhotographyProvider {

    override val providerId: String = "openai-compatible-vision"

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    override fun analyzeScene(
        request: CloudAnalysisRequest,
        cancelSignal: CancelSignal
    ): Result<CloudAnalysisRawResult> {
        if (cancelSignal.isCancelled) {
            return Result.failure(CancellationException("AI analysis cancelled before upload."))
        }
        val endpoint = buildChatCompletionsUrl(request.credentials.baseUrl)
            .getOrElse { return Result.failure(it) }
        if (request.credentials.modelName.isBlank()) {
            return Result.failure(IllegalArgumentException("Model name is not configured."))
        }
        if (request.credentials.apiKey.isBlank()) {
            return Result.failure(IllegalArgumentException("API key is not configured."))
        }

        val imageBase64 = Base64.getEncoder().encodeToString(request.jpegBytes)
        val payloadJson = buildJsonObject {
            put("model", request.credentials.modelName.trim())
            if (request.credentials.modelName.trim() == "deepseek-v4.1-flash") put("thinking", buildJsonObject { put("type", "disabled") })
            put("temperature", 0.1)
            put("max_tokens", 2048)
            put("stream", false)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", request.systemPrompt)
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", request.userContextText)
                        })
                        add(buildJsonObject {
                            put("type", "image_url")
                            put("image_url", buildJsonObject {
                                put("url", "data:image/jpeg;base64,$imageBase64")
                                put("detail", "auto")
                            })
                        })
                    })
                })
            })
        }.toString()

        val payloadBytes = payloadJson.toByteArray(StandardCharsets.UTF_8)
        return executeSingleJsonPost(
            endpoint = endpoint,
            credentials = request.credentials,
            payloadBytes = payloadBytes,
            cancelSignal = cancelSignal
        )
    }

    override fun testConnection(
        credentials: CloudModelCredentials,
        cancelSignal: CancelSignal
    ): ConnectionTestResult {
        val startMs = System.currentTimeMillis()
        if (cancelSignal.isCancelled) {
            return ConnectionTestResult(success = false, latencyMs = 0L, message = "Cancelled.")
        }
        val endpoint = buildChatCompletionsUrl(credentials.baseUrl)
            .getOrElse { err ->
                return ConnectionTestResult(
                    success = false,
                    latencyMs = System.currentTimeMillis() - startMs,
                    message = err.message ?: "Invalid Base URL."
                )
            }
        if (credentials.modelName.isBlank()) {
            return ConnectionTestResult(success = false, message = "Model name is required.")
        }
        if (credentials.apiKey.isBlank()) {
            return ConnectionTestResult(success = false, message = "API key is required.")
        }

        val probePayload = buildJsonObject {
            put("model", credentials.modelName.trim())
            if (credentials.modelName.trim() == "deepseek-v4.1-flash") put("thinking", buildJsonObject { put("type", "disabled") })
            put("temperature", 0.0)
            put("max_tokens", 2048)
            put("stream", false)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", "Name the two colors left to right. Reply with two English words only.")
                        })
                        add(buildJsonObject {
                            put("type", "image_url")
                            put("image_url", buildJsonObject { put("url", "data:image/png;base64,$TEST_CHART") })
                        })
                    })
                })
            })
        }.toString().toByteArray(StandardCharsets.UTF_8)

        val result = executeSingleJsonPost(
            endpoint = endpoint,
            credentials = credentials,
            payloadBytes = probePayload,
            cancelSignal = cancelSignal
        )
        val totalMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        return result.fold(
            onSuccess = { raw ->
                val answer = raw.rawModelText.lowercase().replace(Regex("[^a-z]+"), " ").trim()
                if (answer != "red blue") return ConnectionTestResult(false, raw.httpStatusCode, totalMs,
                    "Vision test failed: incorrect chart colors.")
                ConnectionTestResult(
                    success = true,
                    httpStatusCode = raw.httpStatusCode,
                    latencyMs = totalMs,
                    message = "Connected (${raw.httpStatusCode}, ${totalMs}ms).",
                    modelEcho = raw.modelReturned ?: credentials.modelName.trim()
                )
            },
            onFailure = { err ->
                ConnectionTestResult(
                    success = false,
                    latencyMs = totalMs,
                    message = sanitizeErrorMessage(err.message ?: err::class.java.simpleName)
                )
            }
        )
    }

    private fun executeSingleJsonPost(
        endpoint: URL,
        credentials: CloudModelCredentials,
        payloadBytes: ByteArray,
        cancelSignal: CancelSignal
    ): Result<CloudAnalysisRawResult> {
        val timeoutMs = credentials.timeoutSeconds
            .coerceIn(CloudModelConfig.MIN_TIMEOUT_SECONDS, CloudModelConfig.MAX_TIMEOUT_SECONDS) * 1000

        var conn: HttpURLConnection? = null
        var unregisterCancel: (() -> Unit)? = null
        try {
            if (cancelSignal.isCancelled) {
                return Result.failure(CancellationException("Request cancelled."))
            }
            val tUploadStart = System.nanoTime()
            val connection = (endpoint.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = minOf(timeoutMs, 12_000)
                readTimeout = timeoutMs
                doOutput = true
                doInput = true
                useCaches = false
                instanceFollowRedirects = false
                setFixedLengthStreamingMode(payloadBytes.size)
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Connection", "keep-alive")
                setRequestProperty("Authorization", "Bearer ${credentials.apiKey.trim()}")
            }
            conn = connection
            unregisterCancel = cancelSignal.registerHook {
                java.util.concurrent.ForkJoinPool.commonPool().execute { runCatching { connection.disconnect() } }
            }

            if (cancelSignal.isCancelled) {
                return Result.failure(CancellationException("Request cancelled."))
            }

            connection.outputStream.use { out ->
                out.write(payloadBytes)
                out.flush()
            }
            val tUploadDone = System.nanoTime()

            if (cancelSignal.isCancelled) {
                return Result.failure(CancellationException("Request cancelled."))
            }

            val statusCode = connection.responseCode
            if (statusCode in 300..399) {
                return Result.failure(IOException("HTTP redirect ($statusCode) refused for API key safety."))
            }
            val responseBody = readBoundedBody(
                if (statusCode in 200..299) connection.inputStream else connection.errorStream,
                maxBytes = 512 * 1024
            )
            val tResponseDone = System.nanoTime()

            if (cancelSignal.isCancelled) {
                return Result.failure(CancellationException("Request cancelled."))
            }

            val uploadMs = ((tUploadDone - tUploadStart) / 1_000_000L).coerceAtLeast(0L)
            val cloudMs = ((tResponseDone - tUploadDone) / 1_000_000L).coerceAtLeast(0L)

            if (statusCode !in 200..299) {
                val apiError = extractApiErrorMessage(responseBody)
                return Result.failure(
                    IOException("Cloud API HTTP $statusCode${if (apiError != null) ": $apiError" else ""}")
                )
            }

            val parsed = extractChatCompletionText(responseBody)
                .getOrElse { return Result.failure(it) }

            return Result.success(
                CloudAnalysisRawResult(
                    rawModelText = parsed.first,
                    httpStatusCode = statusCode,
                    uploadAndNetworkMs = uploadMs,
                    cloudResponseMs = cloudMs,
                    modelReturned = parsed.second
                )
            )
        } catch (ce: CancellationException) {
            return Result.failure(ce)
        } catch (t: Throwable) {
            if (cancelSignal.isCancelled) {
                return Result.failure(CancellationException("Request cancelled."))
            }
            return Result.failure(IOException(sanitizeErrorMessage(t.message ?: t::class.java.simpleName), t))
        } finally {
            unregisterCancel?.invoke()
            // Keep-alive pools reuse cleanly when input streams are drained & closed;
            // only disconnect on cancel so keep-alive stays warm on normal completions.
            if (cancelSignal.isCancelled) {
                runCatching { conn?.disconnect() }
            }
        }
    }

    fun buildChatCompletionsUrl(rawBaseUrl: String): Result<URL> {
        val normalized = normalizeBaseUrl(rawBaseUrl)
            ?: return Result.failure(IllegalArgumentException("Base URL must be a valid URL."))
        val uri = try {
            URI(normalized)
        } catch (t: Throwable) {
            return Result.failure(IllegalArgumentException("Malformed Base URL: ${t.message}"))
        }
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()
        if (host.isNullOrBlank()) {
            return Result.failure(IllegalArgumentException("Base URL must include a valid host."))
        }
        val isLoopback = host == "127.0.0.1" || host == "localhost" || host == "::1"
        when (scheme) {
            "https" -> Unit
            "http" -> {
                if (!allowLoopbackHttp || !isLoopback) {
                    return Result.failure(SecurityException("Cleartext HTTP is prohibited; use HTTPS."))
                }
            }
            else -> return Result.failure(SecurityException("Unsupported URL scheme '$scheme'; HTTPS required."))
        }
        val finalUrlStr = if (normalized.endsWith("/chat/completions")) {
            normalized
        } else {
            "$normalized/chat/completions"
        }
        return runCatching { URL(finalUrlStr) }
    }

    private fun extractChatCompletionText(responseBody: String): Result<Pair<String, String?>> {
        val root = try {
            json.parseToJsonElement(responseBody).jsonObject
        } catch (t: Throwable) {
            return Result.failure(IOException("Invalid JSON response from cloud endpoint: ${t.message}"))
        }
        val modelReturned = root["model"]?.jsonPrimitive?.contentOrNull
        val choices = root["choices"] as? JsonArray
            ?: return Result.failure(IOException("Cloud response missing 'choices' array."))
        if (choices.size != 1) return Result.failure(IOException("Expected one response."))
        val firstChoice = choices.firstOrNull() as? JsonObject
            ?: return Result.failure(IOException("Cloud response returned empty 'choices'."))
        val finishReason = firstChoice["finish_reason"]?.jsonPrimitive?.contentOrNull?.lowercase()
        if (finishReason == "length") {
            return Result.failure(IOException("Cloud model output was truncated (finish_reason=length)."))
        }
        if (finishReason != null && finishReason != "stop") return Result.failure(IOException("Incomplete model response."))
        val message = firstChoice["message"] as? JsonObject
            ?: return Result.failure(IOException("Cloud response missing 'choices[0].message'."))
        val contentElem = message["content"]
            ?: return Result.failure(IOException("Cloud response missing 'message.content'."))

        val contentText = when (contentElem) {
            is JsonPrimitive -> contentElem.contentOrNull.orEmpty()
            is JsonArray -> contentElem.mapNotNull { part ->
                val obj = part as? JsonObject ?: return@mapNotNull null
                if (obj["type"]?.jsonPrimitive?.contentOrNull == "text") {
                    obj["text"]?.jsonPrimitive?.contentOrNull
                } else {
                    null
                }
            }.joinToString("\n")
            else -> ""
        }.trim()

        if (contentText.isEmpty()) {
            return Result.failure(IOException("Cloud model returned empty message content."))
        }
        return Result.success(contentText to modelReturned)
    }

    private fun extractApiErrorMessage(responseBody: String): String? {
        if (responseBody.isBlank()) return null
        return runCatching {
            val root = json.parseToJsonElement(responseBody).jsonObject
            val errObj = root["error"] as? JsonObject
            val msg = errObj?.get("message")?.jsonPrimitive?.contentOrNull
                ?: root["message"]?.jsonPrimitive?.contentOrNull
            msg?.trim()?.take(180)?.let { sanitizeErrorMessage(it) }
        }.getOrNull() ?: sanitizeErrorMessage(responseBody.trim().take(120))
    }

    private fun readBoundedBody(stream: java.io.InputStream?, maxBytes: Int): String {
        if (stream == null) return ""
        BufferedInputStream(stream).use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (total < maxBytes) {
                val read = input.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (read <= 0) break
                out.write(buf, 0, read)
                total += read
            }
            return out.toString(StandardCharsets.UTF_8.name())
        }
    }

    companion object {
        private const val TEST_CHART = "iVBORw0KGgoAAAANSUhEUgAAAIAAAACACAIAAABMXPacAAABjUlEQVR4nO3RwQnAABCEwOu/6aSIPIYlgn8F77mbRvs/o/0N8AkNWEb7G+ATGjCN9jfAJzRgGe1vgE9owDTa3wCf0IBltL8BPqEB02h/A3xCA5bR/gb4hAZMo/0N8AkNWEb7G+ATGjCN9jfAJzRgGe1vgE9owDTa3wCf0IBltL8BPqEB02h/A3xCA5bR/gb4hAZMo/0N8AkNWEb7G+ATGjCN9jfAJzRgGe1vgE9owDTa3wCf0IBltL8BPqEB02h/A3xCA5bR/gb4hAZMo/0N8AkNWEb7G+ATGjCN9jfAJzRgGe1vgE9owDTa3wCf0IBltL8BPqEB02h/A3xCA5bR/gb4hAZMo/0N8AkNWEb7G+ATGjCN9jfAJzRgGe1vgE9owDTa3wCf0IBltL8BPqEB02h/A3xCA5bR/gb4hAZMo/0N8AkNWEb7G+ATGjCN9jfAJzRgGe1vgE9owDTa3wCf0IBltL8BPqEB02h/A3xCA5bR/gb4hAZMo/0N8AkNWEb7G+ATGjCN9jfAJ/x6wAtcqMOygwgKqgAAAABJRU5ErkJggg=="

        fun normalizeBaseUrl(raw: String): String? {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return null
            return trimmed
        }

        fun sanitizeErrorMessage(raw: String): String {
            return raw
                .replace(Regex("Bearer\\s+[A-Za-z0-9._\\-]+", RegexOption.IGNORE_CASE), "Bearer ***REDACTED***")
                .replace(Regex("sk-[A-Za-z0-9._\\-]{8,}"), "***REDACTED_KEY***")
                .take(240)
        }
    }
}
