package com.paos.phoneagent

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.WindowRecomposerFactory
import androidx.compose.ui.platform.WindowRecomposerPolicy
import androidx.compose.ui.platform.createLifecycleAwareWindowRecomposer
import androidx.compose.ui.unit.dp
import com.paos.locale.PaosDesign
import com.paos.locale.PaosDisclosureBody
import com.paos.locale.PaosMotion
import com.paos.locale.paosPage
import com.paos.locale.paosPress
import com.paos.phoneagent.ui.ChatActionButton
import java.time.Duration
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowLooper

private fun frame() {
    Snapshot.sendApplyNotifications()
    ShadowLooper.idleMainLooper(17, TimeUnit.MILLISECONDS)
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w393dp-h852dp-port-xhdpi")
class ChatMotionHostTest {
    @Test
    fun releasingStopAfterCompletionCannotSendADraft() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val root = controller.get().window.decorView
        val running = mutableStateOf(true)
        var sends = 0
        var stops = 0
        try {
            controller.get().setContent {
                PaosDesign {
                    val active = running.value
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        ChatActionButton(active, enabled = true) { if (active) stops++ else sends++ }
                    }
                }
            }
            repeat(20) { frame() }
            var down = 0L
            fun touch(action: Int) {
                val now = SystemClock.uptimeMillis()
                if (action == MotionEvent.ACTION_DOWN) down = now
                val event = MotionEvent.obtain(down, now, action, root.width / 2f, root.height / 2f, 0)
                root.dispatchTouchEvent(event)
                event.recycle()
                frame()
            }
            touch(MotionEvent.ACTION_DOWN)
            running.value = false
            repeat(3) { frame() }
            touch(MotionEvent.ACTION_UP)
            assertEquals(0, sends)
            assertEquals(0, stops)
            touch(MotionEvent.ACTION_DOWN)
            touch(MotionEvent.ACTION_UP)
            assertEquals(1, sends)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w393dp-h852dp-port-xhdpi")
class DisclosureMotionHostTest {
    @Test
    fun closingReleasesControlsBeforeTheSpaceCollapses() {
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        ShadowChoreographer.setPaused(true)
        val expanded = mutableStateOf(true)
        var height = 0
        var controls = 0
        try {
            controller.get().setContent {
                PaosDesign {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.onSizeChanged { height = it.height }) {
                            PaosDisclosureBody(expanded.value) {
                                DisposableEffect(Unit) {
                                    controls++
                                    onDispose { controls-- }
                                }
                                Box(Modifier.fillMaxWidth().height(120.dp))
                            }
                        }
                    }
                }
            }
            repeat(24) { frame() }
            val fullHeight = height
            assertTrue(fullHeight > 0)
            assertEquals(1, controls)
            val root = controller.get().window.decorView
            val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            fun sample(): Int {
                frame()
                root.draw(canvas)
                return height
            }
            expanded.value = false
            val closing = List(6) { sample() }
            assertEquals(0, controls)
            assertTrue("No intermediate size: $closing of $fullHeight", height in 1 until fullHeight)
            expanded.value = true
            repeat(60) { sample() }
            assertEquals(fullHeight, height)
            assertEquals(1, controls)
            expanded.value = false
            repeat(60) { sample() }
            bitmap.recycle()
            assertEquals(0, height)
            assertEquals(0, controls)
        } finally {
            controller.pause().stop().destroy()
            ShadowChoreographer.setPaused(false)
        }
    }
}

/** Elapsed time on the host with a software canvas. No device GPU or display timings. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w393dp-h852dp-port-xhdpi")
class MotionHostTest {
    @Test
    fun transitionDuringScroll() {
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        exercise(false)
        exercise(true)
        RuntimeEnvironment.setQualifiers("en-rUS-w320dp-h600dp-port-night-xhdpi")
        exercise(false)
        RuntimeEnvironment.setQualifiers("zh-rCN-w960dp-h600dp-land-night-mdpi")
        exercise(false)
    }

    @OptIn(ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
    private fun exercise(reduced: Boolean) {
        val scale = object : MotionDurationScale { override val scaleFactor = if (reduced) 0f else 1f }
        WindowRecomposerPolicy.withFactory(
            WindowRecomposerFactory { it.createLifecycleAwareWindowRecomposer(scale) }
        ) { measureList(reduced) }
    }

    private fun measureList(reduced: Boolean) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        ShadowChoreographer.setPaused(true)
        val activity = controller.get()
        val root = activity.window.decorView
        val tab = mutableIntStateOf(0)
        val motion = mutableStateOf(true)
        val list = LazyListState()
        var compositions = 0
        var measurements = 0
        var clicks = 0
        lateinit var coordinates: LayoutCoordinates
        activity.setContent {
            PaosDesign {
                val feed: @Composable () -> Unit = remember {
                    {
                        val animated = motion.value
                        LazyColumn(
                            state = list,
                            modifier = Modifier.fillMaxSize().onGloballyPositioned { coordinates = it }
                        ) {
                            items(count = 2000, key = { it }) { index ->
                                SideEffect { compositions++ }
                                val feedback = if (animated) {
                                    Modifier.animateItem(null, PaosMotion.placement, null).paosPress()
                                } else Modifier
                                Text(
                                    "任务 $index • Calendar",
                                    modifier = Modifier.fillMaxWidth().height(56.dp)
                                        .layout { m, constraints ->
                                            measurements++
                                            val child = m.measure(constraints)
                                            layout(child.width, child.height) { child.place(0, 0) }
                                        }
                                        .then(feedback).clickable { clicks++ }
                                        .background(MaterialTheme.colorScheme.surface).padding(12.dp),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
                val transform = if (motion.value) Modifier.paosPage(tab.intValue) else Modifier
                Box(Modifier.fillMaxSize().then(transform).drawWithContent {
                    drawContent()
                    drawRect(Color.Red, size = Size(12f, 12f))
                }) { feed() }
            }
        }

        try {
            repeat(24) { frame() }
            tab.intValue = 2
            repeat(24) { frame() }
            tab.intValue = 0
            repeat(24) { frame() }
            val image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(image)
            val top = coordinates.positionInWindow().y.toInt()
            fun measuredX(): Int {
                root.draw(canvas)
                return (0 until 100).first { image.getPixel(it, top + 5) == android.graphics.Color.RED }
            }
            val restingX = measuredX()
            val before = compositions to measurements
            tab.intValue = 1
            val offsets = List(18) {
                frame()
                measuredX() - restingX
            }
            println("motion_offsets reduced=$reduced x=$offsets count=$compositions measures=$measurements")
            assertEquals("Translation rebuilt a row", before, compositions to measurements)
            assertEquals(0, offsets.last())
            if (reduced) assertTrue("Disabled motion moved: $offsets", offsets.all { it == 0 })
            else {
                assertTrue("No detectable transition: $offsets", offsets.any { it > 0 })
                assertTrue("Unexpected rebound: $offsets", offsets.dropWhile { it == 0 }.zipWithNext().all { (a, b) -> a >= b })
            }
            repeat(6) { tab.intValue = it % 2; frame(); frame() }
            repeat(18) { frame() }
            assertEquals(restingX, measuredX())
            assertEquals(before, compositions to measurements)

            val down = SystemClock.uptimeMillis()
            fun touch(action: Int, y: Float) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 80f, y, 0)
                root.dispatchTouchEvent(event)
                event.recycle()
                frame()
            }
            val y = coordinates.positionInWindow().y + 38f
            touch(MotionEvent.ACTION_DOWN, y)
            repeat(4) { frame() }
            touch(MotionEvent.ACTION_UP, y)
            repeat(16) { frame() }
            assertEquals(1, clicks)
            touch(MotionEvent.ACTION_DOWN, y)
            touch(MotionEvent.ACTION_CANCEL, y)
            repeat(16) { frame() }
            assertEquals(1, clicks)
            if (reduced) { image.recycle(); return }

            for (switchTabs in listOf(false, true)) {
                val samples = listOf(mutableListOf<Long>(), mutableListOf<Long>())
                // Same starting position, deltas, clock and visible data with balanced ordering.
                for (mode in listOf(0, 1, 1, 0)) {
                    motion.value = mode == 1
                    list.requestScrollToItem(0)
                    repeat(20) { frame() }
                    repeat(80) { i ->
                        if (switchTabs && i % 12 == 0) tab.intValue = 1 - tab.intValue
                        val start = System.nanoTime()
                        list.dispatchRawDelta(16f)
                        frame()
                        root.draw(canvas)
                        if (i >= 20) samples[mode].add(System.nanoTime() - start)
                    }
                    assertTrue(list.firstVisibleItemIndex > 0)
                }
                samples.forEachIndexed { mode, values ->
                    val times = values.sorted()
                    println("motion_host switch=$switchTabs width=${root.width} height=${root.height} motion=$mode " +
                        "n=${times.size} median_ns=${times[times.size / 2]} p95_ns=${times[times.size * 95 / 100 - 1]}")
                }
            }
            image.recycle()
        } finally {
            controller.pause().stop().destroy()
            ShadowChoreographer.setPaused(false)
            ShadowLooper.idleMainLooper(48, TimeUnit.MILLISECONDS)
        }
    }
}
