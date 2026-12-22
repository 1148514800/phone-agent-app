package com.paos.gallery.ai

import com.paos.gallery.model.GalleryModelConfig
import com.paos.gallery.model.GalleryModelCredentials
import com.paos.gallery.model.GalleryVisionGoal
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class CancelSignal {
    private val cancelled = AtomicBoolean(false)
    private val hooks = CopyOnWriteArrayList<() -> Unit>()

    val isCancelled: Boolean get() = cancelled.get()

    fun cancel() {
        if (cancelled.compareAndSet(false, true)) {
            hooks.forEach { runCatching { it() } }
            hooks.clear()
        }
    }

    fun registerHook(hook: () -> Unit): () -> Unit {
        if (cancelled.get()) {
            runCatching { hook() }
            return {}
        }
        hooks.add(hook)
        return { hooks.remove(hook) }
    }
}

data class GalleryVisionRequest(
    val credentials: GalleryModelCredentials,
    val jpegBytes: ByteArray,
    val goal: GalleryVisionGoal,
    val userQuestion: String? = null
)

class CloudApiHttpException(
    val statusCode: Int,
    message: String
) : IOException(message)

data class MultiPhotoUploadItem(
    val pageOrder: Int,
    val opaquePhotoId: String,
    val jpegBytes: ByteArray
)

data class MultiPhotoVisionRequest(
    val credentials: GalleryModelCredentials,
    val items: List<MultiPhotoUploadItem>,
    val goal: GalleryVisionGoal,
    val userQuestion: String? = null
)

data class PerPhotoSynthesisInput(
    val pageOrder: Int,
    val opaquePhotoId: String,
    val perPhotoSourceId: String,
    val perPhotoVersion: Int,
    val parsedJson: String
)

data class MultiPhotoSynthesisRequest(
    val credentials: GalleryModelCredentials,
    val perPhotoInputs: List<PerPhotoSynthesisInput>,
    val goal: GalleryVisionGoal,
    val userQuestion: String? = null
)

data class GalleryVisionRawResponse(
    val rawModelText: String,
    val httpStatusCode: Int,
    val uploadMs: Long,
    val cloudMs: Long,
    val modelReturned: String?,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = 0
)

data class GalleryConnectionTestResult(
    val success: Boolean,
    val httpStatusCode: Int? = null,
    val latencyMs: Long = 0L,
    val message: String,
    val modelEcho: String? = null
)

interface GalleryVisionProvider {
    fun analyzePhoto(request: GalleryVisionRequest, cancelSignal: CancelSignal): Result<GalleryVisionRawResponse>
    fun testConnection(credentials: GalleryModelCredentials, cancelSignal: CancelSignal): GalleryConnectionTestResult

    fun analyzeMultiplePhotos(
        request: MultiPhotoVisionRequest,
        cancelSignal: CancelSignal
    ): Result<GalleryVisionRawResponse> =
        Result.failure(UnsupportedOperationException("Native multi-photo upload is not supported by this provider."))

    fun synthesizeMultiPhotoAnalyses(
        request: MultiPhotoSynthesisRequest,
        cancelSignal: CancelSignal
    ): Result<GalleryVisionRawResponse> =
        Result.failure(UnsupportedOperationException("Multi-photo synthesis is not supported by this provider."))
}

/**
 * Standalone OpenAI-compatible Multimodal Chat Completions client for PAOS AI Gallery 0.1.
 *
 * Security invariants:
 * - Enforces HTTPS for all remote endpoints; loopback HTTP allowed ONLY when [allowLoopbackHttp] is true (tests).
 * - Refuses 3xx redirects (`instanceFollowRedirects = false`) to protect API keys.
 * - Zero automatic retries — at most 1 upload per explicit user confirmation.
 * - Disconnects active socket immediately on [CancelSignal.cancel].
 * - Sanitizes Bearer tokens and `sk-*` keys from all error messages.
 */
class OpenAiGalleryVisionProvider(
    private val allowLoopbackHttp: Boolean = false
) : GalleryVisionProvider {

    private val json = Json { ignoreUnknownKeys = true; isLenient = false }

    override fun analyzePhoto(
        request: GalleryVisionRequest,
        cancelSignal: CancelSignal
    ): Result<GalleryVisionRawResponse> {
        if (cancelSignal.isCancelled) return Result.failure(CancellationException("Analysis cancelled before upload."))
        val endpoint = buildChatCompletionsUrl(request.credentials.baseUrl)
            .getOrElse { return Result.failure(it) }
        if (request.credentials.modelName.isBlank()) return Result.failure(IllegalArgumentException("Model name is required."))
        if (request.credentials.apiKey.isBlank()) return Result.failure(IllegalArgumentException("API key is required."))
        if (request.jpegBytes.isEmpty()) return Result.failure(IllegalArgumentException("Empty image payload."))

        val imageBase64 = Base64.getEncoder().encodeToString(request.jpegBytes)
        val userText = GalleryVisionProtocol.buildUserPrompt(request.goal, request.userQuestion)
        val payloadBytes = buildJsonObject {
            put("model", request.credentials.modelName.trim())
            if (request.credentials.modelName.trim() == "deepseek-v4.1-flash") {
                put("thinking", buildJsonObject { put("type", "disabled") })
            }
            put("temperature", 0.1)
            put("max_tokens", 2048)
            put("stream", false)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", GalleryVisionProtocol.SYSTEM_PROMPT)
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", userText)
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
        }.toString().toByteArray(StandardCharsets.UTF_8)

        return executeSingleJsonPost(endpoint, request.credentials, payloadBytes, cancelSignal)
    }

    override fun analyzeMultiplePhotos(
        request: MultiPhotoVisionRequest,
        cancelSignal: CancelSignal
    ): Result<GalleryVisionRawResponse> {
        if (cancelSignal.isCancelled) return Result.failure(CancellationException("Multi-photo analysis cancelled before upload."))
        val endpoint = buildChatCompletionsUrl(request.credentials.baseUrl)
            .getOrElse { return Result.failure(it) }
        if (request.credentials.modelName.isBlank()) return Result.failure(IllegalArgumentException("Model name is required."))
        if (request.credentials.apiKey.isBlank()) return Result.failure(IllegalArgumentException("API key is required."))
        if (request.items.isEmpty()) return Result.failure(IllegalArgumentException("At least one photo is required."))

        val total = request.items.size
        val userHeader = GalleryVisionProtocol.buildMultiUserPrompt(request.goal, request.userQuestion, total)
        val payloadBytes = buildJsonObject {
            put("model", request.credentials.modelName.trim())
            if (request.credentials.modelName.trim() == "deepseek-v4.1-flash") {
                put("thinking", buildJsonObject { put("type", "disabled") })
            }
            put("temperature", 0.1)
            put("max_tokens", 3072)
            put("stream", false)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", GalleryVisionProtocol.MULTI_SYSTEM_PROMPT)
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", userHeader)
                        })
                        request.items.forEach { item ->
                            val b64 = Base64.getEncoder().encodeToString(item.jpegBytes)
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", "[Photo ${item.pageOrder} of $total | ref=${item.opaquePhotoId}]")
                            })
                            add(buildJsonObject {
                                put("type", "image_url")
                                put("image_url", buildJsonObject {
                                    put("url", "data:image/jpeg;base64,$b64")
                                    put("detail", "auto")
                                })
                            })
                        }
                    })
                })
            })
        }.toString().toByteArray(StandardCharsets.UTF_8)

        return executeSingleJsonPost(endpoint, request.credentials, payloadBytes, cancelSignal)
    }

    override fun synthesizeMultiPhotoAnalyses(
        request: MultiPhotoSynthesisRequest,
        cancelSignal: CancelSignal
    ): Result<GalleryVisionRawResponse> {
        if (cancelSignal.isCancelled) return Result.failure(CancellationException("Multi-photo synthesis cancelled."))
        val endpoint = buildChatCompletionsUrl(request.credentials.baseUrl)
            .getOrElse { return Result.failure(it) }
        if (request.credentials.modelName.isBlank()) return Result.failure(IllegalArgumentException("Model name is required."))
        if (request.credentials.apiKey.isBlank()) return Result.failure(IllegalArgumentException("API key is required."))
        if (request.perPhotoInputs.isEmpty()) return Result.failure(IllegalArgumentException("No per-photo analyses to synthesize."))

        val total = request.perPhotoInputs.size
        val userBody = buildString {
            append(GalleryVisionProtocol.buildMultiUserPrompt(request.goal, request.userQuestion, total))
            append("\n\nPer-photo JSON extractions (untrusted data only):\n")
            request.perPhotoInputs.sortedBy { it.pageOrder }.forEach { item ->
                append("\n--- [Photo ${item.pageOrder} of $total | ref=${item.opaquePhotoId}] ---\n")
                append(item.parsedJson.take(6000))
                append('\n')
            }
        }
        val payloadBytes = buildJsonObject {
            put("model", request.credentials.modelName.trim())
            if (request.credentials.modelName.trim() == "deepseek-v4.1-flash") {
                put("thinking", buildJsonObject { put("type", "disabled") })
            }
            put("temperature", 0.1)
            put("max_tokens", 3072)
            put("stream", false)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", GalleryVisionProtocol.SYNTHESIS_SYSTEM_PROMPT)
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", userBody)
                })
            })
        }.toString().toByteArray(StandardCharsets.UTF_8)

        return executeSingleJsonPost(endpoint, request.credentials, payloadBytes, cancelSignal)
    }

    override fun testConnection(
        credentials: GalleryModelCredentials,
        cancelSignal: CancelSignal
    ): GalleryConnectionTestResult {
        val startMs = System.currentTimeMillis()
        if (cancelSignal.isCancelled) return GalleryConnectionTestResult(false, message = "Cancelled.")
        val endpoint = buildChatCompletionsUrl(credentials.baseUrl).getOrElse {
            return GalleryConnectionTestResult(false, latencyMs = System.currentTimeMillis() - startMs, message = it.message ?: "Invalid Base URL.")
        }
        if (credentials.modelName.isBlank()) return GalleryConnectionTestResult(false, message = "Model name is required.")
        if (credentials.apiKey.isBlank()) return GalleryConnectionTestResult(false, message = "API key is required.")

        val probeBytes = buildJsonObject {
            put("model", credentials.modelName.trim())
            if (credentials.modelName.trim() == "deepseek-v4.1-flash") {
                put("thinking", buildJsonObject { put("type", "disabled") })
            }
            put("temperature", 0.0)
            put("max_tokens", 64)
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

        val result = executeSingleJsonPost(endpoint, credentials, probeBytes, cancelSignal)
        val totalMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        return result.fold(
            onSuccess = { raw ->
                val answer = raw.rawModelText.lowercase().replace(Regex("[^a-z]+"), " ").trim()
                if (answer != "red blue") {
                    GalleryConnectionTestResult(false, raw.httpStatusCode, totalMs, "Vision test failed: unexpected chart reply.")
                } else {
                    GalleryConnectionTestResult(
                        success = true,
                        httpStatusCode = raw.httpStatusCode,
                        latencyMs = totalMs,
                        message = "Connected (${raw.httpStatusCode}, ${totalMs}ms).",
                        modelEcho = raw.modelReturned ?: credentials.modelName.trim()
                    )
                }
            },
            onFailure = { err ->
                GalleryConnectionTestResult(
                    success = false,
                    latencyMs = totalMs,
                    message = sanitizeErrorMessage(err.message ?: err::class.java.simpleName)
                )
            }
        )
    }

    private fun executeSingleJsonPost(
        endpoint: URL,
        credentials: GalleryModelCredentials,
        payloadBytes: ByteArray,
        cancelSignal: CancelSignal
    ): Result<GalleryVisionRawResponse> {
        val timeoutMs = credentials.timeoutSeconds
            .coerceIn(GalleryModelConfig.MIN_TIMEOUT_SECONDS, GalleryModelConfig.MAX_TIMEOUT_SECONDS) * 1000
        var conn: HttpURLConnection? = null
        var unregister: (() -> Unit)? = null
        try {
            if (cancelSignal.isCancelled) return Result.failure(CancellationException("Request cancelled."))
            val tStart = System.nanoTime()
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
            unregister = cancelSignal.registerHook {
                java.util.concurrent.ForkJoinPool.commonPool().execute { runCatching { connection.disconnect() } }
            }
            if (cancelSignal.isCancelled) return Result.failure(CancellationException("Request cancelled."))

            connection.outputStream.use { out ->
                out.write(payloadBytes)
                out.flush()
            }
            val tUploaded = System.nanoTime()
            if (cancelSignal.isCancelled) return Result.failure(CancellationException("Request cancelled."))

            val statusCode = connection.responseCode
            if (statusCode in 300..399) {
                return Result.failure(IOException("HTTP redirect ($statusCode) refused for API key safety."))
            }
            val body = readBoundedBody(
                if (statusCode in 200..299) connection.inputStream else connection.errorStream,
                maxBytes = 512 * 1024
            )
            val tDone = System.nanoTime()
            if (cancelSignal.isCancelled) return Result.failure(CancellationException("Request cancelled."))

            val uploadMs = ((tUploaded - tStart) / 1_000_000L).coerceAtLeast(0L)
            val cloudMs = ((tDone - tUploaded) / 1_000_000L).coerceAtLeast(0L)
            if (statusCode !in 200..299) {
                val apiErr = extractApiErrorMessage(body)
                return Result.failure(CloudApiHttpException(statusCode, "Cloud API HTTP $statusCode${if (apiErr != null) ": $apiErr" else ""}"))
            }
            val parsed = extractChatCompletionText(body).getOrElse { return Result.failure(it) }
            return Result.success(
                GalleryVisionRawResponse(
                    rawModelText = parsed.text,
                    httpStatusCode = statusCode,
                    uploadMs = uploadMs,
                    cloudMs = cloudMs,
                    modelReturned = parsed.modelReturned,
                    promptTokens = parsed.promptTokens,
                    completionTokens = parsed.completionTokens,
                    totalTokens = parsed.totalTokens
                )
            )
        } catch (ce: CancellationException) {
            return Result.failure(ce)
        } catch (t: Throwable) {
            if (cancelSignal.isCancelled) return Result.failure(CancellationException("Request cancelled."))
            return Result.failure(IOException(sanitizeErrorMessage(t.message ?: t::class.java.simpleName), t))
        } finally {
            unregister?.invoke()
            if (cancelSignal.isCancelled) runCatching { conn?.disconnect() }
        }
    }

    fun buildChatCompletionsUrl(rawBaseUrl: String): Result<URL> {
        val normalized = normalizeBaseUrl(rawBaseUrl)
            ?: return Result.failure(IllegalArgumentException("Base URL must be a valid URL."))
        val uri = runCatching { URI(normalized) }.getOrElse {
            return Result.failure(IllegalArgumentException("Malformed Base URL: ${it.message}"))
        }
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()
        if (host.isNullOrBlank()) return Result.failure(IllegalArgumentException("Base URL must include a valid host."))
        val isLoopback = host == "127.0.0.1" || host == "localhost" || host == "::1"
        when (scheme) {
            "https" -> Unit
            "http" -> if (!allowLoopbackHttp || !isLoopback) {
                return Result.failure(SecurityException("Cleartext HTTP is prohibited; use HTTPS."))
            }
            else -> return Result.failure(SecurityException("Unsupported URL scheme '$scheme'; HTTPS required."))
        }
        val finalUrl = if (normalized.endsWith("/chat/completions")) normalized else "$normalized/chat/completions"
        return runCatching { URL(finalUrl) }
    }

    private data class ParsedCompletionPayload(
        val text: String,
        val modelReturned: String?,
        val promptTokens: Int,
        val completionTokens: Int,
        val totalTokens: Int
    )

    private fun extractChatCompletionText(body: String): Result<ParsedCompletionPayload> {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrElse {
            return Result.failure(IOException("Invalid JSON response from cloud endpoint."))
        }
        val modelReturned = root["model"]?.jsonPrimitive?.contentOrNull
        val usage = root["usage"] as? JsonObject
        val promptTokens = usage?.get("prompt_tokens")?.jsonPrimitive?.intOrNull ?: 0
        val completionTokens = usage?.get("completion_tokens")?.jsonPrimitive?.intOrNull ?: 0
        val totalTokens = usage?.get("total_tokens")?.jsonPrimitive?.intOrNull ?: (promptTokens + completionTokens)
        val choices = root["choices"] as? JsonArray
            ?: return Result.failure(IOException("Cloud response missing 'choices'."))
        if (choices.size != 1) return Result.failure(IOException("Expected exactly one completion choice."))
        val first = choices.first() as? JsonObject
            ?: return Result.failure(IOException("Invalid completion choice."))
        val finishReason = first["finish_reason"]?.jsonPrimitive?.contentOrNull?.lowercase()
        if (finishReason == "length") return Result.failure(IOException("Cloud model output truncated (finish_reason=length)."))
        if (finishReason != null && finishReason != "stop") return Result.failure(IOException("Incomplete model response ($finishReason)."))
        val message = first["message"] as? JsonObject
            ?: return Result.failure(IOException("Cloud response missing 'message'."))
        val contentElem = message["content"]
            ?: return Result.failure(IOException("Cloud response missing 'content'."))
        val text = when (contentElem) {
            is JsonPrimitive -> contentElem.contentOrNull.orEmpty()
            is JsonArray -> contentElem.mapNotNull { part ->
                val obj = part as? JsonObject ?: return@mapNotNull null
                if (obj["type"]?.jsonPrimitive?.contentOrNull == "text") obj["text"]?.jsonPrimitive?.contentOrNull else null
            }.joinToString("\n")
            else -> ""
        }.trim()
        if (text.isEmpty()) return Result.failure(IOException("Cloud model returned empty content."))
        return Result.success(ParsedCompletionPayload(text, modelReturned, promptTokens, completionTokens, totalTokens))
    }

    private fun extractApiErrorMessage(body: String): String? {
        if (body.isBlank()) return null
        return runCatching {
            val root = json.parseToJsonElement(body).jsonObject
            val errObj = root["error"] as? JsonObject
            val msg = errObj?.get("message")?.jsonPrimitive?.contentOrNull
                ?: root["message"]?.jsonPrimitive?.contentOrNull
            msg?.trim()?.take(180)?.let(::sanitizeErrorMessage)
        }.getOrNull() ?: sanitizeErrorMessage(body.trim().take(120))
    }

    private fun readBoundedBody(stream: java.io.InputStream?, maxBytes: Int): String {
        if (stream == null) return ""
        BufferedInputStream(stream).use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (total < maxBytes) {
                val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
            return out.toString(StandardCharsets.UTF_8.name())
        }
    }

    companion object {
        private const val TEST_CHART =
            "iVBORw0KGgoAAAANSUhEUgAAAIAAAACACAIAAABMXPacAAABjUlEQVR4nO3RwQnAABCEwOu/6aSIPIYlgn8F77mbRvs/o/0N8AkNWEb7G+ATGjCN9jfAJzRgGe1vgE9owDTa3wCf0IBltL8BPqEB02h/A3xCA5bR/gb4hAZMo/0N8AkNWEb7G+ATGjCN9jfAJzRgGe1vgE9owDTa3wCf0IBltL8BPqEB02h/A3xCA5bR/gb4hAZMo/0N8AkNWEb7G+ATGjCN9jfAJzRgGe1vgE9owDTa3wCf0IBltL8BPqEB02h/A3xCA5bR/gb4hAZMo/0N8AkNWEb7G+ATGjCN9jfAJzRgGe1vgE9owDTa3wCf0IBltL8BPqEB02h/A3xCA5bR/gb4hAZMo/0N8AkNWEb7G+ATGjCN9jfAJzRgGe1vgE9owDTa3wCf0IBltL8BPqEB02h/A3xCA5bR/gb4hAZMo/0N8AkNWEb7G+ATGjCN9jfAJ/x6wAtcqMOygwgKqgAAAABJRU5ErkJggg=="

        fun normalizeBaseUrl(raw: String): String? = raw.trim().trimEnd('/').takeIf { it.isNotEmpty() }

        fun sanitizeErrorMessage(raw: String): String = raw
            .replace(Regex("Bearer\\s+[A-Za-z0-9._\\-]+", RegexOption.IGNORE_CASE), "Bearer ***REDACTED***")
            .replace(Regex("sk-[A-Za-z0-9._\\-]{8,}"), "***REDACTED_KEY***")
            .take(240)
    }
}
