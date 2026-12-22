package com.paos.gallery.semantic

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import com.paos.gallery.model.SemanticModelInfo
import java.io.Closeable
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.sqrt

/**
 * Pure vector arithmetic helpers usable on both JVM and Android.
 */
object VectorMath {
    fun l2Normalize(vec: FloatArray): FloatArray {
        var sumSq = 0.0
        for (v in vec) sumSq += v.toDouble() * v.toDouble()
        val norm = sqrt(sumSq)
        if (norm <= 1e-12 || !norm.isFinite()) return FloatArray(vec.size)
        val inv = (1.0 / norm).toFloat()
        return FloatArray(vec.size) { i -> vec[i] * inv }
    }

    fun dotProduct(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var acc = 0f
        for (i in a.indices) acc += a[i] * b[i]
        return if (acc.isFinite()) acc else 0f
    }

    /**
     * Converts an ARGB `224x224` pixel array into SigLIP 2 CHW float32 tensor `[1, 3, 224, 224]`
     * normalized with `mean = [0.5, 0.5, 0.5]`, `std = [0.5, 0.5, 0.5]`:
     * `(channel / 255.0f - 0.5f) / 0.5f == (channel / 127.5f) - 1.0f`.
     */
    fun argbToSigLipChwFloat(pixels: IntArray, width: Int, height: Int): FloatArray {
        val plane = width * height
        require(pixels.size >= plane) { "Pixel buffer too small for ${width}x${height}." }
        val out = FloatArray(3 * plane)
        val inv = 1f / 127.5f
        for (i in 0 until plane) {
            val p = pixels[i]
            val r = (p ushr 16) and 0xFF
            val g = (p ushr 8) and 0xFF
            val b = p and 0xFF
            out[i] = r * inv - 1f
            out[plane + i] = g * inv - 1f
            out[2 * plane + i] = b * inv - 1f
        }
        return out
    }
}

/**
 * Local on-device vision-text dual-encoder abstraction.
 * Runs strictly locally — zero network calls!
 */
interface LocalSemanticEmbedder : Closeable {
    val modelId: String
    val modelVersion: String
    val embeddingDimensions: Int
    val hardwareAcceleration: String

    fun isAvailable(): Boolean
    fun encodeImageBitmap(bitmap224: Bitmap): Result<FloatArray>
    fun encodeImageChwFloat(chwFloat: FloatArray, width: Int = 224, height: Int = 224): Result<FloatArray>
    fun encodeText(query: String): Result<FloatArray>
    fun releaseVisionSession()
    fun releaseTextSession()
}

/**
 * Real ONNX Runtime dual-encoder implementation for `google/siglip2-base-patch16-224` INT8
 * (`onnx-community/siglip2-base-patch16-224-ONNX`, Apache-2.0).
 *
 * Resource & honesty design:
 * - Uses ONNX Runtime CPU execution provider (`arm64-v8a` NEON / XNNPACK) and honestly reports `"CPU"`.
 * - Lazy-loads `vision_model_int8.onnx` (90 MB) independently of `text_model_int8.onnx` (270 MB)
 *   so batch image indexing does NOT load the text encoder into RAM, and vice versa!
 */
class OnnxSigLip2Embedder(
    private val modelDirProvider: () -> File,
    override val modelId: String = SemanticModelInfo.DEFAULT_MODEL_ID,
    private val modelVersionProvider: () -> String = { SemanticModelInfo.DEFAULT_MODEL_VERSION },
    override val embeddingDimensions: Int = 768
) : LocalSemanticEmbedder {

    override val modelVersion: String
        get() = modelVersionProvider()

    override val hardwareAcceleration: String = "CPU"

    private val lock = Any()
    private var env: OrtEnvironment? = null
    private var visionSession: OrtSession? = null
    private var textSession: OrtSession? = null
    private var tokenizer: SentencePieceTokenizer? = null
    private var loadedBundleKey: String? = null

    private fun visionFile(): File = File(modelDirProvider(), VISION_FILE_NAME)
    private fun textFile(): File = File(modelDirProvider(), TEXT_FILE_NAME)
    private fun tokenizerFile(): File = File(modelDirProvider(), TOKENIZER_FILE_NAME)

    private fun currentBundleKey(): String = "${modelDirProvider().absolutePath}|$modelVersion"

    /**
     * 0.2 Audit Fix #5: Whenever model weights, tokenizer, directory, or preprocessing version changes,
     * immediately release old ONNX sessions and tokenizer BEFORE loading new ones!
     */
    private fun ensureSessionsMatchActiveBundleLocked() {
        val key = currentBundleKey()
        if (loadedBundleKey != null && loadedBundleKey != key) {
            runCatching { visionSession?.close() }
            runCatching { textSession?.close() }
            visionSession = null
            textSession = null
            tokenizer = null
        }
        loadedBundleKey = key
    }

    override fun isAvailable(): Boolean =
        visionFile().isFile && visionFile().length() >= VISION_MIN_BYTES &&
            textFile().isFile && textFile().length() >= TEXT_MIN_BYTES &&
            tokenizerFile().isFile && tokenizerFile().length() >= TOKENIZER_MIN_BYTES

    private fun ensureEnv(): OrtEnvironment {
        env?.let { return it }
        return OrtEnvironment.getEnvironment().also { env = it }
    }

    private fun createCpuSessionOptions(): OrtSession.SessionOptions {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        return OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
    }

    private fun ensureVisionSession(): OrtSession {
        ensureSessionsMatchActiveBundleLocked()
        visionSession?.let { return it }
        val file = visionFile()
        require(file.isFile) { "Vision ONNX model missing: ${file.name}" }
        val ortEnv = ensureEnv()
        createCpuSessionOptions().use { opts ->
            return ortEnv.createSession(file.absolutePath, opts).also { visionSession = it }
        }
    }

    private fun ensureTextSessionAndTokenizer(): Pair<OrtSession, SentencePieceTokenizer> {
        ensureSessionsMatchActiveBundleLocked()
        val tok = tokenizer ?: SentencePieceTokenizer.loadFromFile(tokenizerFile()).also { tokenizer = it }
        val sess = textSession ?: run {
            val file = textFile()
            require(file.isFile) { "Text ONNX model missing: ${file.name}" }
            val ortEnv = ensureEnv()
            createCpuSessionOptions().use { opts ->
                ortEnv.createSession(file.absolutePath, opts).also { textSession = it }
            }
        }
        return sess to tok
    }

    override fun encodeImageBitmap(bitmap224: Bitmap): Result<FloatArray> {
        val scaled = if (bitmap224.width == INPUT_SIZE && bitmap224.height == INPUT_SIZE) {
            bitmap224
        } else {
            Bitmap.createScaledBitmap(bitmap224, INPUT_SIZE, INPUT_SIZE, true)
        }
        return try {
            val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
            scaled.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
            val chw = VectorMath.argbToSigLipChwFloat(pixels, INPUT_SIZE, INPUT_SIZE)
            encodeImageChwFloat(chw, INPUT_SIZE, INPUT_SIZE)
        } finally {
            if (scaled !== bitmap224 && !scaled.isRecycled) scaled.recycle()
        }
    }

    override fun encodeImageChwFloat(chwFloat: FloatArray, width: Int, height: Int): Result<FloatArray> =
        synchronized(lock) {
            runCatching {
                val sess = ensureVisionSession()
                val ortEnv = ensureEnv()
                val inputName = sess.inputNames.firstOrNull { it.contains("pixel") } ?: sess.inputNames.first()
                val shape = longArrayOf(1L, 3L, height.toLong(), width.toLong())
                OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(chwFloat), shape).use { tensor ->
                    sess.run(mapOf(inputName to tensor)).use { result ->
                        val vec = extractPooledVector(result)
                        VectorMath.l2Normalize(vec)
                    }
                }
            }
        }

    override fun encodeText(query: String): Result<FloatArray> =
        synchronized(lock) {
            runCatching {
                val clean = query.trim()
                require(clean.isNotEmpty()) { "Query must not be blank." }
                val (sess, tok) = ensureTextSessionAndTokenizer()
                val ortEnv = ensureEnv()
                val tokenIds = tok.encode(clean, SentencePieceTokenizer.DEFAULT_MAX_LENGTH)
                val shape = longArrayOf(1L, tokenIds.size.toLong())

                val inputs = linkedMapOf<String, OnnxTensor>()
                try {
                    val idInputName = sess.inputNames.firstOrNull { it.contains("input_ids") } ?: sess.inputNames.first()
                    inputs[idInputName] = OnnxTensor.createTensor(ortEnv, LongBuffer.wrap(tokenIds), shape)
                    // Some exports optionally accept attention_mask
                    val maskName = sess.inputNames.firstOrNull { it.contains("attention_mask") }
                    if (maskName != null) {
                        val mask = LongArray(tokenIds.size) { i -> if (tokenIds[i] != tok.padId.toLong()) 1L else 0L }
                        inputs[maskName] = OnnxTensor.createTensor(ortEnv, LongBuffer.wrap(mask), shape)
                    }
                    sess.run(inputs).use { result ->
                        val vec = extractPooledVector(result)
                        VectorMath.l2Normalize(vec)
                    }
                } finally {
                    inputs.values.forEach { runCatching { it.close() } }
                }
            }
        }

    private fun extractPooledVector(result: OrtSession.Result): FloatArray {
        // SigLIP 2 ONNX outputs `pooler_output` (or `image_embeds` / `text_embeds`) of shape [1, 768]
        val preferred = listOf("pooler_output", "image_embeds", "text_embeds")
        val targetTensor = preferred.firstNotNullOfOrNull { name ->
            runCatching { result.get(name).orElse(null) as? OnnxTensor }.getOrNull()
        } ?: (0 until result.size()).asSequence().mapNotNull { i ->
            result.get(i) as? OnnxTensor
        }.firstOrNull { t ->
            val dims = t.info.shape
            dims.size == 2 && dims[0] == 1L && dims[1] == embeddingDimensions.toLong()
        } ?: (result.get(0) as OnnxTensor)

        val fb = targetTensor.floatBuffer
        val arr = FloatArray(fb.remaining())
        fb.get(arr)
        return if (arr.size >= embeddingDimensions) arr.copyOf(embeddingDimensions) else arr
    }

    override fun releaseVisionSession() = synchronized(lock) {
        runCatching { visionSession?.close() }
        visionSession = null
    }

    override fun releaseTextSession() = synchronized(lock) {
        runCatching { textSession?.close() }
        textSession = null
    }

    override fun close() = synchronized(lock) {
        releaseVisionSession()
        releaseTextSession()
        tokenizer = null
        loadedBundleKey = null
    }

    companion object {
        const val INPUT_SIZE = 224
        const val VISION_FILE_NAME = "vision_model_int8.onnx"
        const val TEXT_FILE_NAME = "text_model_int8.onnx"
        const val TOKENIZER_FILE_NAME = "tokenizer.model"
        const val VISION_MIN_BYTES = 40_000_000L
        const val TEXT_MIN_BYTES = 260_000_000L
        const val TOKENIZER_MIN_BYTES = 3_000_000L
    }
}
