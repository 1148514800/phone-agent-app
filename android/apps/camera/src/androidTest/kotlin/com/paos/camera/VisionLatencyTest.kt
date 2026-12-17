package com.paos.camera

import android.graphics.*
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.camera.ai.*
import com.paos.camera.control.CameraControlState
import java.io.ByteArrayOutputStream
import org.junit.*

/** Explicit lab invocation only. No preview, personal images, credential export or retries. */
class VisionLatencyTest {
    @Test fun syntheticChart() {
        val args = InstrumentationRegistry.getArguments()
        Assume.assumeTrue(args.getString("cloudChart") == "yes")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val credentials = requireNotNull(AiCameraModelConfigStore(context).readCredentialsForRequest())
        val client = OpenAiMultimodalPhotographyProvider()
        withCameraTestScreen("Synthetic vision test") {
            if (args.getString("probe") == "yes") {
                val response = client.testConnection(credentials, CancelSignal())
                Log.i("Chart04","vision=${response.success} ms=${response.latencyMs}")
                Assert.assertTrue(response.success)
                return@withCameraTestScreen
            }
            measureChart(args, client, credentials)
        }
    }

    private fun measureChart(args: android.os.Bundle, client: OpenAiMultimodalPhotographyProvider,
        credentials: CloudModelCredentials) {
        val chart = Bitmap.createBitmap(1200,900,Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        Canvas(chart).apply {
            paint.shader = LinearGradient(0f,0f,1200f,0f,Color.BLACK,Color.WHITE,Shader.TileMode.CLAMP)
            drawPaint(paint)
            paint.shader = null
            paint.color = Color.RED
            drawCircle(360f,360f,135f,paint)
            paint.color = Color.BLUE
            drawRect(805f,560f,920f,675f,paint)
        }
        var valid = 0
        val sizes = args.getString("sizes","1024").split(",").map(String::toInt)
        for (edge in sizes) {
            require(edge in listOf(512,768,1024))
            val start = System.nanoTime()
            fun ms() = (System.nanoTime()-start)/1_000_000
            val bytes = ByteArrayOutputStream().apply {
                Bitmap.createScaledBitmap(chart,edge,edge*3/4,true).compress(Bitmap.CompressFormat.JPEG,82,this)
            }.toByteArray()
            val req = CloudAnalysisRequest(credentials,AiPhotographyPromptBuilder.buildSystemPrompt(),
                AiPhotographyPromptBuilder.buildUserContextText("Focus on the largest shape. Describe lighting direction.",CameraControlState(),null,null,"0",null,1f,edge,edge*3/4),bytes)
            val prep = ms()
            val result = client.analyzeScene(req,CancelSignal())
            val raw = result.getOrNull()
            if (raw == null) {
                val it = result.exceptionOrNull()!!
                Log.i("Chart04","edge=$edge failed=${it.javaClass.simpleName} ms=${ms()}")
                continue
            }
            val parsed = AiStrategyParserValidator.parseAndValidate(raw.rawModelText,null).getOrNull()
            val total = ms()
            if (parsed != null) valid++
            Log.i("Chart04","edge=$edge bytes=${bytes.size} prep=$prep upload=${raw.uploadAndNetworkMs} response=${raw.cloudResponseMs} total=$total valid=${parsed!=null} box=${parsed?.subjectBox} subject=${parsed?.primarySubject?.take(40)} scene=${parsed?.sceneSummary?.take(70)}")
        }
        Assert.assertEquals(sizes.size, valid)
    }
}

internal fun withCameraTestScreen(label: String, block: () -> Unit) {
    // HyperOS may suspend background instrumentation. Use a foreground test-only activity.
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val monitor = instrumentation.addMonitor(androidx.activity.ComponentActivity::class.java.name, null, false)
    instrumentation.uiAutomation.executeShellCommand(
        "am start -W -n com.paos.camera/androidx.activity.ComponentActivity"
    ).use { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).readBytes() }
    val foreground = requireNotNull(monitor.waitForActivityWithTimeout(5000))
    instrumentation.removeMonitor(monitor)
    try {
        instrumentation.runOnMainSync {
            foreground.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            foreground.setContentView(android.widget.TextView(foreground).apply {
                text = "PAOS · AI Camera · $label"
                gravity = android.view.Gravity.CENTER
            })
        }
        block()
    } finally {
        instrumentation.runOnMainSync { foreground.finish() }
    }
}
