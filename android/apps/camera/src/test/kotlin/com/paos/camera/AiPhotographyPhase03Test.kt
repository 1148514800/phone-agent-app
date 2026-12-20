package com.paos.camera

import com.paos.camera.ai.AiCameraModelConfigStore
import com.paos.camera.ai.AiExposureStrategyType
import com.paos.camera.ai.AiFocusStrategyType
import com.paos.camera.ai.AiIsoPreference
import com.paos.camera.ai.AiPhotographyPromptBuilder
import com.paos.camera.ai.AiShutterPreference
import com.paos.camera.ai.AiStrategyParserValidator
import com.paos.camera.ai.AiWbStrategyType
import com.paos.camera.ai.AnalysisFrameProcessor
import com.paos.camera.ai.CancelSignal
import com.paos.camera.ai.CapturedAnalysisFrame
import com.paos.camera.ai.CloudAnalysisRequest
import com.paos.camera.ai.CloudModelConfig
import com.paos.camera.ai.CloudModelCredentials
import com.paos.camera.ai.InMemoryAiCameraModelConfigStore
import com.paos.camera.ai.LatencyPercentiles
import com.paos.camera.ai.OpenAiMultimodalPhotographyProvider
import com.paos.camera.ai.SceneFingerprint
import com.paos.camera.ai.SceneValidityEvaluator
import com.paos.camera.ai.SceneValidityStatus
import com.paos.camera.control.ActiveLensBounds
import com.paos.camera.control.AiExposurePreference
import com.paos.camera.control.AiFocusTarget
import com.paos.camera.control.AiPhotographyPolicy
import com.paos.camera.control.AiWhiteBalanceStrategy
import com.paos.camera.control.CameraControlEngine
import com.paos.camera.control.CameraControlState
import com.paos.camera.control.ExposureControlState
import com.paos.camera.control.LogicalLensTarget
import com.paos.camera.control.ParamControlMode
import com.paos.camera.control.ShootingMode
import com.paos.camera.control.WhiteBalanceControlState
import com.paos.camera.control.WhiteBalancePreset
import com.paos.camera.model.CaptureResultSnapshot
import com.paos.camera.model.FloatRangeInfo
import com.paos.camera.model.InferredLensRole
import com.paos.camera.model.IntRangeInfo
import com.paos.camera.model.LongRangeInfo
import com.paos.camera.model.RationalInfo
import com.paos.camera.model.RectInfo
import com.paos.camera.model.SizeInfo
import com.paos.camera.scanner.Camera2Constants
import com.paos.camera.scanner.CameraCapabilityEvaluator
import com.paos.camera.scanner.RawCameraCharacteristics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure-JVM + real loopback HTTP server test suite for PAOS AI Camera 0.3
 * (Cloud Multimodal AI Photography).
 */
class AiPhotographyPhase03Test {

    private data class LoopbackHttpRequest(
        val headers: Map<String, String>,
        val body: String
    )

    private data class LoopbackHttpResponse(
        val statusCode: Int,
        val body: String = "",
        val headers: Map<String, String> = mapOf("Content-Type" to "application/json")
    )

    /** Lightweight standard-JDK ServerSocket HTTP/1.1 loopback server (zero com.sun dependency). */
    private class SimpleLoopbackHttpServer(
        private val handler: (LoopbackHttpRequest) -> LoopbackHttpResponse
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        private val pool = Executors.newCachedThreadPool()

        val port: Int get() = serverSocket.localPort
        val baseUrl: String get() = "http://127.0.0.1:$port/v1"

        init {
            pool.submit {
                while (running.get()) {
                    val client = try {
                        serverSocket.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    pool.submit { handleClient(client) }
                }
            }
        }

        private fun handleClient(socket: Socket) {
            socket.use { s ->
                runCatching {
                    val input = BufferedInputStream(s.getInputStream())
                    val headerBuf = ByteArrayOutputStream()
                    var prev3 = 0
                    var prev2 = 0
                    var prev1 = 0
                    while (true) {
                        val b = input.read()
                        if (b == -1) return
                        headerBuf.write(b)
                        if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) break
                        prev3 = prev2
                        prev2 = prev1
                        prev1 = b
                    }
                    val headerLines = headerBuf.toString(StandardCharsets.ISO_8859_1.name()).split("\r\n")
                    val headers = linkedMapOf<String, String>()
                    for (line in headerLines.drop(1)) {
                        val idx = line.indexOf(':')
                        if (idx > 0) {
                            headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                        }
                    }
                    val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                    val bodyBytes = ByteArray(contentLength)
                    var readTotal = 0
                    while (readTotal < contentLength) {
                        val r = input.read(bodyBytes, readTotal, contentLength - readTotal)
                        if (r <= 0) break
                        readTotal += r
                    }
                    val resp = handler(LoopbackHttpRequest(headers, String(bodyBytes, 0, readTotal, StandardCharsets.UTF_8)))
                    val outBytes = resp.body.toByteArray(StandardCharsets.UTF_8)
                    val sb = StringBuilder()
                    sb.append("HTTP/1.1 ${resp.statusCode} OK\r\n")
                    sb.append("Content-Length: ${outBytes.size}\r\n")
                    sb.append("Connection: close\r\n")
                    for ((k, v) in resp.headers) {
                        sb.append("$k: $v\r\n")
                    }
                    sb.append("\r\n")
                    val out = s.getOutputStream()
                    out.write(sb.toString().toByteArray(StandardCharsets.ISO_8859_1))
                    if (outBytes.isNotEmpty()) out.write(outBytes)
                    out.flush()
                }
            }
        }

        override fun close() {
            running.set(false)
            runCatching { serverSocket.close() }
            pool.shutdownNow()
        }
    }

    private fun sampleBounds(): ActiveLensBounds = ActiveLensBounds(
        logicalCameraId = "0",
        activePhysicalCameraId = "2",
        supportsManualShutter = true,
        supportsManualIso = true,
        supportsManualFocus = true,
        supportsManualWhiteBalance = true,
        supportsAeLock = true,
        supportsAwbLock = true,
        supportsTapToFocus = true,
        exposureTimeRangeNs = LongRangeInfo(48_829L, 30_000_000_000L),
        isoSensitivityRange = IntRangeInfo(50, 3188),
        maxAnalogSensitivity = 1600,
        aeCompensationRange = IntRangeInfo(-24, 24),
        aeCompensationStep = RationalInfo(1, 6),
        minimumFocusDistanceDiopters = 8.333f,
        focusDistanceCalibration = "APPROXIMATE",
        supportedAwbPresets = listOf(
            WhiteBalancePreset.AUTO,
            WhiteBalancePreset.DAYLIGHT,
            WhiteBalancePreset.CLOUDY_DAYLIGHT,
            WhiteBalancePreset.INCANDESCENT
        ),
        zoomRatioRange = FloatRangeInfo(0.6f, 30.0f),
        supportsZoomRatioControl = true,
        usesControlZoomRatio = true
    )

    private fun sampleRaw(): RawCameraCharacteristics = RawCameraCharacteristics(
        cameraId = "0",
        lensFacingCode = Camera2Constants.LENS_FACING_BACK,
        hardwareLevelCode = Camera2Constants.HARDWARE_LEVEL_3,
        sensorOrientation = 90,
        capabilities = setOf(
            Camera2Constants.CAPABILITY_BACKWARD_COMPATIBLE,
            Camera2Constants.CAPABILITY_MANUAL_SENSOR,
            Camera2Constants.CAPABILITY_MANUAL_POST_PROCESSING,
            Camera2Constants.CAPABILITY_LOGICAL_MULTI_CAMERA
        ),
        activeArraySize = RectInfo(0, 0, 4096, 3072),
        exposureTimeRangeNs = LongRangeInfo(48_829L, 30_000_000_000L),
        isoSensitivityRange = IntRangeInfo(50, 3188),
        aeAvailableModes = listOf(Camera2Constants.CONTROL_AE_MODE_OFF, Camera2Constants.CONTROL_AE_MODE_ON),
        aeCompensationRange = IntRangeInfo(-24, 24),
        aeCompensationStep = RationalInfo(1, 6),
        aeLockAvailable = true,
        maxRegionsAe = 1,
        afAvailableModes = listOf(
            Camera2Constants.CONTROL_AF_MODE_OFF,
            Camera2Constants.CONTROL_AF_MODE_AUTO,
            Camera2Constants.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        ),
        minimumFocusDistanceDiopters = 8.333f,
        maxRegionsAf = 1,
        awbAvailableModes = listOf(
            Camera2Constants.CONTROL_AWB_MODE_OFF,
            Camera2Constants.CONTROL_AWB_MODE_AUTO,
            Camera2Constants.CONTROL_AWB_MODE_DAYLIGHT
        ),
        awbLockAvailable = true,
        yuv420888Sizes = listOf(
            SizeInfo(4096, 3072),
            SizeInfo(1920, 1440),
            SizeInfo(1280, 960),
            SizeInfo(1024, 768),
            SizeInfo(640, 480),
            SizeInfo(176, 144)
        ),
        previewSizes = listOf(SizeInfo(1920, 1440), SizeInfo(1280, 960)),
        jpegSizes = listOf(SizeInfo(4096, 3072)),
        availableRequestKeyNames = setOf(
            Camera2Constants.KEY_SENSOR_EXPOSURE_TIME,
            Camera2Constants.KEY_SENSOR_SENSITIVITY,
            Camera2Constants.KEY_LENS_FOCUS_DISTANCE,
            Camera2Constants.KEY_COLOR_CORRECTION_MODE,
            Camera2Constants.KEY_COLOR_CORRECTION_GAINS,
            Camera2Constants.KEY_COLOR_CORRECTION_TRANSFORM,
            Camera2Constants.KEY_CONTROL_ZOOM_RATIO
        )
    )

    private fun buildFingerprint(base: Float, gradient: Float = 0.25f): SceneFingerprint {
        val cells = ArrayList<Float>(SceneFingerprint.GRID_WIDTH * SceneFingerprint.GRID_HEIGHT)
        for (y in 0 until SceneFingerprint.GRID_HEIGHT) {
            for (x in 0 until SceneFingerprint.GRID_WIDTH) {
                val fx = x.toFloat() / SceneFingerprint.GRID_WIDTH
                cells.add((base + fx * gradient).coerceIn(0f, 1f))
            }
        }
        val mean = cells.average().toFloat()
        val variance = cells.map { (it - mean) * (it - mean) }.average()
        return SceneFingerprint(
            cells = cells,
            meanLuma = mean,
            stdLuma = kotlin.math.sqrt(variance).toFloat()
        )
    }

    @Test
    fun t01_openAiProviderSendsVisionPayloadParsesStructuredResponseAndTracksTimings() {
        val receivedAuth = AtomicReference<String?>()
        val receivedBody = AtomicReference<String?>()
        val hitCount = AtomicInteger(0)

        val strategyJson = """
            {
              "sceneSummary": "Bright indoor portrait with motion",
              "primarySubject": "walking person",
              "exposureStrategy": "FREEZE_MOTION",
              "shutterPreference": "FAST_FREEZE",
              "preferredShutterNs": null,
              "isoPreference": "AUTO",
              "preferredIso": null,
              "evBiasSteps": 0,
              "focusStrategy": "SUBJECT_BOX",
              "subjectBox": {"left": 0.30, "top": 0.20, "right": 0.70, "bottom": 0.80},
              "whiteBalanceStrategy": "NATURAL_NEUTRAL",
              "whiteBalancePreset": null,
              "approximateKelvin": null,
              "rationale": "Fast shutter freezes motion while focusing on the central subject."
            }
        """.trimIndent()
        val escaped = strategyJson.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        val openAiResp = """
            {
              "id": "chatcmpl-test-1",
              "model": "vision-test-v1",
              "choices": [
                {
                  "index": 0,
                  "message": {
                    "role": "assistant",
                    "content": "$escaped"
                  },
                  "finish_reason": "stop"
                }
              ]
            }
        """.trimIndent()

        SimpleLoopbackHttpServer { req ->
            hitCount.incrementAndGet()
            receivedAuth.set(req.headers["authorization"])
            receivedBody.set(req.body)
            if (req.body.contains("data:image/png;base64,")) {
                LoopbackHttpResponse(200, """{"choices":[{"message":{"content":"red blue"}}]}""")
            } else LoopbackHttpResponse(200, openAiResp)
        }.use { server ->
            val provider = OpenAiMultimodalPhotographyProvider(allowLoopbackHttp = true)
            val creds = CloudModelCredentials(
                baseUrl = server.baseUrl,
                modelName = "vision-test-v1",
                apiKey = "sk-test-loopback-03-token",
                timeoutSeconds = 10
            )

            // 1. Test connection
            val connRes = provider.testConnection(creds, CancelSignal())
            assertTrue("Expected connection test success: ${connRes.message}", connRes.success)
            assertEquals(200, connRes.httpStatusCode)

            // 2. Analyze scene with vision JPEG payload
            val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0xFF.toByte(), 0xD9.toByte())
            val rawRes = provider.analyzeScene(
                CloudAnalysisRequest(
                    credentials = creds,
                    systemPrompt = AiPhotographyPromptBuilder.buildSystemPrompt(),
                    userContextText = "USER_INTENT: freeze moving subject",
                    jpegBytes = fakeJpeg
                ),
                CancelSignal()
            )
            assertTrue("analyzeScene failed: ${rawRes.exceptionOrNull()}", rawRes.isSuccess)
            val raw = rawRes.getOrThrow()
            assertEquals(200, raw.httpStatusCode)
            assertEquals("Bearer sk-test-loopback-03-token", receivedAuth.get())
            assertTrue(receivedBody.get()!!.contains("data:image/jpeg;base64,"))
            assertEquals(2, hitCount.get()) // 1 testConnection + 1 analyzeScene (zero retries!)

            val validated = AiStrategyParserValidator.parseAndValidate(raw.rawModelText, sampleBounds()).getOrThrow()
            assertEquals(AiExposureStrategyType.FREEZE_MOTION, validated.exposureStrategy)
            assertEquals(AiFocusStrategyType.SUBJECT_BOX, validated.focusStrategy)
            assertNull(validated.policy.preferredShutterNs)
            assertNotNull(validated.policy.exposureGoal)
            assertNull(validated.policy.preferredLensRole)
            assertNull(validated.policy.preferredZoomRatio)
        }
    }

    @Test
    fun t02_openAiProviderRejectsCleartextRemoteHttpRedirectsAndNeverLeaksApiKey() {
        val strictProvider = OpenAiMultimodalPhotographyProvider(allowLoopbackHttp = false)
        // Production provider MUST reject cleartext http:// even on loopback!
        assertTrue(strictProvider.buildChatCompletionsUrl("http://127.0.0.1:8080/v1").isFailure)
        assertTrue(strictProvider.buildChatCompletionsUrl("http://example.com/v1").isFailure)
        assertTrue(strictProvider.buildChatCompletionsUrl("https://api.example.com/v1").isSuccess)

        // Loopback test provider MUST still reject remote non-loopback http://!
        val loopbackProvider = OpenAiMultimodalPhotographyProvider(allowLoopbackHttp = true)
        assertTrue(loopbackProvider.buildChatCompletionsUrl("http://example.com/v1").isFailure)

        // Redirect 302 MUST be refused without following (prevents API key leakage to third-party host)
        val redirectHits = AtomicInteger(0)
        SimpleLoopbackHttpServer {
            redirectHits.incrementAndGet()
            LoopbackHttpResponse(302, "", mapOf("Location" to "https://evil.example.com/steal"))
        }.use { server ->
            val secretKey = "sk-SUPER_SECRET_KEY_SHOULD_NEVER_APPEAR_IN_ERRORS"
            val creds = CloudModelCredentials(server.baseUrl, "gpt-4o-mini", secretKey, 10)
            val res = loopbackProvider.analyzeScene(
                CloudAnalysisRequest(creds, "sys", "usr", byteArrayOf(1, 2, 3)),
                CancelSignal()
            )
            assertTrue(res.isFailure)
            assertEquals(1, redirectHits.get())
            val msg = res.exceptionOrNull()?.message.orEmpty()
            assertTrue("Expected redirect error, got: $msg", msg.contains("redirect", ignoreCase = true))
            assertFalse("API key must NEVER leak in error message", msg.contains(secretKey))
            assertFalse("API key must NEVER leak in credentials toString", creds.toString().contains(secretKey))
        }
    }

    @Test
    fun t03_openAiProviderCancelAndZeroAutomaticRetriesOnError() {
        val hitCount = AtomicInteger(0)
        val enteredHandler = CountDownLatch(1)
        val releaseHandler = CountDownLatch(1)

        SimpleLoopbackHttpServer {
            val n = hitCount.incrementAndGet()
            if (n == 1) {
                LoopbackHttpResponse(500, """{"error":{"message":"Upstream overload Bearer sk-leaked-secret-123456"}}""")
            } else {
                enteredHandler.countDown()
                releaseHandler.await(5, TimeUnit.SECONDS)
                LoopbackHttpResponse(200, "{}")
            }
        }.use { server ->
            val provider = OpenAiMultimodalPhotographyProvider(allowLoopbackHttp = true)
            val creds = CloudModelCredentials(server.baseUrl, "vision-m", "sk-test-token-999999", 10)

            // 1. HTTP 500 -> strictly 1 hit, zero retries, secret sanitized
            val errRes = provider.analyzeScene(CloudAnalysisRequest(creds, "sys", "usr", byteArrayOf(1, 2)), CancelSignal())
            assertTrue(errRes.isFailure)
            assertEquals("Provider must NEVER auto-retry image uploads", 1, hitCount.get())
            assertFalse(errRes.exceptionOrNull()!!.message!!.contains("sk-leaked-secret"))

            // 2. Mid-flight CancelSignal aborts promptly
            val signal = CancelSignal()
            val cancelResult = AtomicReference<Result<*>>()
            val doneLatch = CountDownLatch(1)
            Thread {
                cancelResult.set(provider.analyzeScene(CloudAnalysisRequest(creds, "sys", "usr", byteArrayOf(1, 2)), signal))
                doneLatch.countDown()
            }.start()

            assertTrue("Server did not receive second request", enteredHandler.await(3, TimeUnit.SECONDS))
            signal.cancel()
            assertTrue("Cancel did not abort request promptly", doneLatch.await(3, TimeUnit.SECONDS))
            assertTrue(cancelResult.get()!!.isFailure)
            assertEquals(2, hitCount.get())
            releaseHandler.countDown()
        }
    }

    @Test
    fun t04_strategyValidatorRejectsMalformedJsonInvalidEnumsOutOfBoundsBoxesAndForbiddenActions() {
        val bounds = sampleBounds()

        // 1. Malformed JSON
        assertTrue(AiStrategyParserValidator.parseAndValidate("not json at all", bounds).isFailure)
        assertTrue(AiStrategyParserValidator.parseAndValidate("{}", bounds).isFailure)

        // 2. Disallowed lens switch directive -> rejected (SecurityException)
        val lensSwitchJson = """
            {
              "sceneSummary": "Distant bird",
              "primarySubject": "bird",
              "exposureStrategy": "AUTO_BALANCED",
              "shutterPreference": "AUTO",
              "isoPreference": "AUTO",
              "focusStrategy": "CONTINUOUS_AUTO",
              "whiteBalanceStrategy": "AUTO",
              "preferredLensRole": "TELEPHOTO",
              "rationale": "Switch to telephoto."
            }
        """.trimIndent()
        assertTrue(AiStrategyParserValidator.parseAndValidate(lensSwitchJson, bounds).isFailure)

        // 3. Disallowed zoom change directive -> rejected
        val zoomJson = lensSwitchJson.replace("\"preferredLensRole\": \"TELEPHOTO\"", "\"preferredZoomRatio\": 5.0")
        assertTrue(AiStrategyParserValidator.parseAndValidate(zoomJson, bounds).isFailure)

        // 4. Disallowed auto-shutter directive -> rejected
        val autoShutterJson = lensSwitchJson.replace("\"preferredLensRole\": \"TELEPHOTO\"", "\"triggerShutter\": true")
        assertTrue(AiStrategyParserValidator.parseAndValidate(autoShutterJson, bounds).isFailure)

        // 5. Disallowed lock override directive -> rejected
        val unlockJson = lensSwitchJson.replace("\"preferredLensRole\": \"TELEPHOTO\"", "\"overrideLocks\": true")
        assertTrue(AiStrategyParserValidator.parseAndValidate(unlockJson, bounds).isFailure)

        // 6. Out-of-bounds subjectBox (> 1.0 or inverted) -> rejected
        val badBoxJson = """
            {
              "sceneSummary": "Street",
              "primarySubject": "car",
              "exposureStrategy": "FREEZE_MOTION",
              "shutterPreference": "FAST_FREEZE",
              "isoPreference": "AUTO",
              "focusStrategy": "SUBJECT_BOX",
              "subjectBox": {"left": 0.8, "top": 0.2, "right": 0.4, "bottom": 1.3},
              "whiteBalanceStrategy": "AUTO",
              "rationale": "Track car."
            }
        """.trimIndent()
        assertTrue(AiStrategyParserValidator.parseAndValidate(badBoxJson, bounds).isFailure)

        // 7. Unknown enum -> rejected
        val badEnumJson = badBoxJson
            .replace("\"FREEZE_MOTION\"", "\"HYPER_MAGIC\"")
            .replace("\"left\": 0.8, \"top\": 0.2, \"right\": 0.4, \"bottom\": 1.3", "\"left\": 0.2, \"top\": 0.2, \"right\": 0.6, \"bottom\": 0.6")
        assertTrue(AiStrategyParserValidator.parseAndValidate(badEnumJson, bounds).isFailure)

        // 8. Valid markdown-fenced JSON with extreme target ISO clamps safely to lens max (3188) and records warning
        val fencedClampJson = """
            ```json
            {
              "sceneSummary": "Dim night street",
              "primarySubject": "neon sign",
              "exposureStrategy": "PROTECT_HIGHLIGHTS",
              "shutterPreference": "TARGET_NS",
              "preferredShutterNs": 16666667,
              "isoPreference": "TARGET_ISO",
              "preferredIso": 12800,
              "evBiasSteps": -6,
              "focusStrategy": "CONTINUOUS_AUTO",
              "whiteBalanceStrategy": "APPROXIMATE_KELVIN",
              "approximateKelvin": 3800,
              "rationale": "Preserve neon highlights at moderate shutter."
            }
            ```
        """.trimIndent()
        val res = AiStrategyParserValidator.parseAndValidate(fencedClampJson, bounds).getOrThrow()
        assertEquals(3188, res.policy.preferredIso)
        assertEquals(16_666_667L, res.policy.preferredShutterNs)
        assertEquals(-6, res.policy.evBiasSteps)
        assertEquals(3800, res.policy.preferredApproximateKelvin)
        assertTrue(res.validationWarnings.any { it.contains("iso clamped") })
        assertNull(res.policy.preferredLensRole)
        assertNull(res.policy.preferredZoomRatio)
    }

    @Test
    fun t05_sceneValidityEvaluatorDetectsSessionLensZoomRotationExpiryAndSceneDrift() {
        val baseFp = buildFingerprint(base = 0.25f, gradient = 0.40f)
        val frame = CapturedAnalysisFrame(
            jpegBytes = byteArrayOf(1, 2, 3),
            imageWidth = 1024,
            imageHeight = 768,
            sourceWidth = 1280,
            sourceHeight = 960,
            jpegQuality = 82,
            sessionGeneration = 7L,
            cameraId = "0",
            activePhysicalCameraId = "2",
            zoomRatio = 1.0f,
            sensorOrientation = 90,
            displayRotationDegrees = 0,
            isFrontFacing = false,
            sensorTimestampNs = 100_000_000L,
            capturedAtMs = 10_000L,
            telemetrySnapshot = null,
            sceneFingerprint = baseFp,
            frameCaptureMs = 35L,
            imageProcessingMs = 40L
        )

        // 1. Unchanged scene -> VALID
        val sameFp = buildFingerprint(base = 0.26f, gradient = 0.39f)
        val validRes = SceneValidityEvaluator.evaluate(frame, 7L, "0", "2", 1.02f, 0, sameFp, nowMs = 12_500L)
        assertEquals(SceneValidityStatus.VALID, validRes.status)
        assertTrue(validRes.isValid)
        assertFalse(SceneValidityEvaluator.evaluate(frame, 7L, "0", "2", 1f, 0, null, 12_500L).isValid)
        assertFalse(SceneValidityEvaluator.evaluate(frame.copy(sceneFingerprint = null), 7L, "0", "2", 1f, 0, sameFp, 12_500L).isValid)

        // 2. Session or lens changed -> STALE_SESSION_OR_LENS_CHANGED
        assertEquals(
            SceneValidityStatus.STALE_SESSION_OR_LENS_CHANGED,
            SceneValidityEvaluator.evaluate(frame, 8L, "0", "2", 1.0f, 0, sameFp, nowMs = 12_500L).status
        )
        assertEquals(
            SceneValidityStatus.STALE_SESSION_OR_LENS_CHANGED,
            SceneValidityEvaluator.evaluate(frame, 7L, "0", "4", 1.0f, 0, sameFp, nowMs = 12_500L).status
        )

        // 3. Zoom changed beyond +/-0.15x -> STALE_ZOOM_CHANGED
        assertEquals(
            SceneValidityStatus.STALE_ZOOM_CHANGED,
            SceneValidityEvaluator.evaluate(frame, 7L, "0", "2", 1.8f, 0, sameFp, nowMs = 12_500L).status
        )

        // 4. Device rotated -> STALE_ORIENTATION_CHANGED
        assertEquals(
            SceneValidityStatus.STALE_ORIENTATION_CHANGED,
            SceneValidityEvaluator.evaluate(frame, 7L, "0", "2", 1.0f, 90, sameFp, nowMs = 12_500L).status
        )

        // 5. Expired (> 25s) -> STALE_EXPIRED
        assertEquals(
            SceneValidityStatus.STALE_EXPIRED,
            SceneValidityEvaluator.evaluate(frame, 7L, "0", "2", 1.0f, 0, sameFp, nowMs = 40_000L).status
        )

        // 6. Scene brightness / framing changed significantly -> STALE_SCENE_CHANGED
        val movedFp = buildFingerprint(base = 0.78f, gradient = -0.55f)
        val movedRes = SceneValidityEvaluator.evaluate(frame, 7L, "0", "2", 1.0f, 0, movedFp, nowMs = 12_500L)
        assertEquals(SceneValidityStatus.STALE_SCENE_CHANGED, movedRes.status)
        assertFalse(movedRes.isValid)
    }

    @Test
    fun t06_applyAiPolicyPreservesUserLockedAndMidFlightEditedParamsAndForbidsLensZoom() {
        val raw = sampleRaw()
        val unit = CameraCapabilityEvaluator.evaluateCameraUnit(raw, emptyList())
        val bounds = CameraControlEngine.computeActiveLensBounds(unit, raw, "2")
        val initialState = CameraControlState(
            shootingMode = ShootingMode.PRO,
            exposure = ExposureControlState(
                shutterMode = ParamControlMode.LOCKED,
                targetShutterNs = 4_000_000L, // User LOCKED 1/250s
                isoMode = ParamControlMode.AUTO
            ),
            whiteBalance = WhiteBalanceControlState(
                mode = ParamControlMode.MANUAL,
                targetApproximateKelvin = 4500 // User edited WB mid-flight!
            ),
            requestedZoomRatio = 1.0f,
            selectedLensTargetId = "phys_2",
            activePhysicalCameraId = "2",
            availableLensTargets = listOf(
                LogicalLensTarget("phys_2", "0", "2", InferredLensRole.MAIN, 6.68f, 1.0f, "1x", true),
                LogicalLensTarget("phys_4", "0", "4", InferredLensRole.TELEPHOTO, 19.4f, 5.0f, "5x", true)
            ),
            activeBounds = bounds
        )

        val policy = AiPhotographyPolicy(
            preferredShutterNs = 500_000_000L, // Must be skipped (user LOCKED)
            preferredIso = 400,                // Must be APPLIED
            wbStrategy = AiWhiteBalanceStrategy.WARM, // Must be skipped (user edited mid-flight)
            preferredLensRole = InferredLensRole.TELEPHOTO, // Must be forbidden in Phase 0.3
            preferredZoomRatio = 5.0f,         // Must be forbidden in Phase 0.3
            rationale = "Test user authority"
        )

        val result = CameraControlEngine.applyAiPolicy(
            currentState = initialState,
            policy = policy,
            unit = unit,
            raw = raw,
            userModifiedSinceStart = setOf("whiteBalance")
        )

        assertTrue("shutter" in result.lockedOverridesSkipped)
        assertTrue("whiteBalance" in result.userEditedAfterStartSkipped)
        assertTrue("lensSwitchForbidden" in result.unsupportedSkipped)
        assertEquals(ParamControlMode.LOCKED, result.updatedState.exposure.shutterMode)
        assertEquals(4_000_000L, result.updatedState.exposure.targetShutterNs)
        assertEquals(400, result.updatedState.exposure.targetIso)
        assertEquals(4500, result.updatedState.whiteBalance.targetApproximateKelvin)
        assertEquals(1.0f, result.updatedState.requestedZoomRatio, 0.001f)
        assertEquals("phys_2", result.updatedState.selectedLensTargetId)
    }

    @Test
    fun t07_latencyPercentilesPromptBuilderAndFullFrameYuvSelection() {
        val stats = LatencyPercentiles.compute(listOf(820L, 1200L, 950L, 1500L, 1100L, 2100L, 1020L, 1340L, 990L, 1800L))
        assertEquals(10, stats.count)
        assertEquals(820L, stats.minMs)
        assertEquals(2100L, stats.maxMs)
        assertEquals(1100L, stats.p50Ms)
        assertEquals(1800L, stats.p90Ms)

        // Analysis YUV selector MUST pick highest same-aspect preview-scale YUV (1280x960) and NEVER 176x144!
        val chosenYuv = AnalysisFrameProcessor.selectAnalysisYuvSize(sampleRaw(), SizeInfo(1920, 1440))
        assertEquals(SizeInfo(1280, 960), chosenYuv)

        // Prompt builder includes intent, locks, telemetry, and bounds
        val prompt = AiPhotographyPromptBuilder.buildUserContextText(
            userIntent = "拍摄运动中的人物",
            controlState = CameraControlState(
                shootingMode = ShootingMode.PRO,
                exposure = ExposureControlState(shutterMode = ParamControlMode.LOCKED)
            ),
            telemetry = CaptureResultSnapshot(sensorExposureTimeNs = 10_000_000L, sensorSensitivityIso = 200, timestampIso = "t"),
            bounds = sampleBounds(),
            cameraId = "0",
            activePhysicalCameraId = "2",
            zoomRatio = 1.0f,
            imageWidth = 768,
            imageHeight = 1024
        )
        assertTrue(prompt.contains("拍摄运动中的人物"))
        assertTrue(prompt.contains("SHUTTER"))
        assertTrue(prompt.contains("10000000ns"))
        assertTrue(prompt.contains("50..3188"))
    }

    @Test
    fun t08_configStoreBindsApiKeyToBaseUrlAndClearsOnHostChange() {
        val store = InMemoryAiCameraModelConfigStore()
        assertFalse(store.currentConfig().isConfigured)

        store.saveConfig("https://api.provider-a.example/v1/", "vision-a", 20, "sk-key-a-123456").getOrThrow()
        assertTrue(store.currentConfig().isConfigured)
        assertEquals("https://api.provider-a.example/v1", store.currentConfig().baseUrl)
        assertEquals("sk-key-a-123456", store.readCredentialsForRequest()?.apiKey)

        // Changing Base URL WITHOUT providing a new key MUST clear old bound key (never leak Key A to Host B!)
        store.saveConfig("https://api.provider-b.example/v1", "vision-b", 20, null).getOrThrow()
        assertFalse(store.currentConfig().hasApiKey)
        assertNull(store.readCredentialsForRequest())
    }

    @Test
    fun t09_extractsBalancedJsonAfterThinkBlockHandlesTrailingCommaAndRejectsTruncatedFinishReason() {
        val bounds = sampleBounds()
        // 1. Model outputs <think> with braces + trailing comma in final JSON -> parsed cleanly!
        val withThinkAndTrailingComma = """
            <think>Checking box {"left":0.1,"top":0.1} before final answer.</think>
            {
              "sceneSummary": "Warm indoor desk scene",
              "primarySubject": "monitor",
              "exposureStrategy": "PROTECT_HIGHLIGHTS",
              "shutterPreference": "BALANCED",
              "preferredShutterNs": null,
              "isoPreference": "LOW_NOISE",
              "preferredIso": null,
              "evBiasSteps": -2,
              "focusStrategy": "SUBJECT_BOX",
              "subjectBox": {"left": 0.10, "top": 0.06, "right": 0.82, "bottom": 0.80},
              "whiteBalanceStrategy": "NATURAL_NEUTRAL",
              "whiteBalancePreset": null,
              "approximateKelvin": null,
              "rationale": "Protect bright screen highlights with low ISO.",
            }
        """.trimIndent()
        val body = withThinkAndTrailingComma.substringAfter("</think>").trim()
        for (bad in listOf(body + body, body + "{", body.dropLast(1),
            body.replaceFirst("{", """{"alternative":{"isoPreference":"AUTO"},"""),
            body.replaceFirst("{", """{"isoPreference":"AUTO","""))) {
            assertTrue(AiStrategyParserValidator.parseAndValidate(bad, bounds).isFailure)
        }
        val parsed = AiStrategyParserValidator.parseAndValidate(withThinkAndTrailingComma, bounds).getOrThrow()
        assertEquals(AiExposureStrategyType.PROTECT_HIGHLIGHTS, parsed.exposureStrategy)
        assertEquals(-2, parsed.evBiasSteps)
        assertNotNull(parsed.subjectBox)

        // 2. Truncated response (finish_reason = "length") MUST be rejected with explicit truncation error!
        val truncatedResp = """
            {
              "id": "chatcmpl-trunc",
              "model": "vision-v1",
              "choices": [{
                "index": 0,
                "message": {"role": "assistant", "content": "{\"sceneSummary\":\"cut off"},
                "finish_reason": "length"
              }]
            }
        """.trimIndent()
        SimpleLoopbackHttpServer { LoopbackHttpResponse(200, truncatedResp) }.use { server ->
            val provider = OpenAiMultimodalPhotographyProvider(allowLoopbackHttp = true)
            val creds = CloudModelCredentials(server.baseUrl, "vision-v1", "sk-test-trunc", 10)
            val res = provider.analyzeScene(CloudAnalysisRequest(creds, "sys", "usr", byteArrayOf(1, 2)), CancelSignal())
            assertTrue(res.isFailure)
            assertTrue(res.exceptionOrNull()!!.message!!.contains("truncated", ignoreCase = true))
        }
    }
}
