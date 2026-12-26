package com.paos.alarm

import android.app.AlarmManager
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.runtime.snapshots.Snapshot
import com.paos.alarm.data.AlarmSpec
import com.paos.alarm.ui.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.TimeUnit

private fun render(language: String) {
    val app = RuntimeEnvironment.getApplication() as AlarmApplication
    org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
    val zh = language == "zh"
    runBlocking {
        app.repository.create(AlarmSpec(6,30,if (zh) "晨跑" else "Morning run",days=31))
        app.repository.create(AlarmSpec(8,15,if (zh) "周末" else "Weekend",days=96))
        app.repository.create(AlarmSpec(13,40,if (zh) "午休" else "Power nap",enabled=false))
    }
    val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
    val root = controller.get().window.decorView
    repeat(20) {
        Snapshot.sendApplyNotifications()
        ShadowLooper.idleMainLooper(100,TimeUnit.MILLISECONDS)
        Thread.sleep(12)
    }
    val bitmap = Bitmap.createBitmap(root.width,root.height,Bitmap.Config.ARGB_8888)
    root.draw(Canvas(bitmap))
    val folder = File(requireNotNull(System.getProperty("alarm.screens")))
    folder.mkdirs()
    File(folder,"home-" + language + ".png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
    controller.pause().stop().destroy()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34], qualifiers="zh-rCN-w393dp-h852dp-normal-long-port-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChineseAlarmScreensTest {
    @Test fun home() = render("zh")
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34], qualifiers="en-rUS-w393dp-h852dp-normal-long-port-night-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EnglishAlarmScreensTest {
    @Test fun home() = render("en")
}
