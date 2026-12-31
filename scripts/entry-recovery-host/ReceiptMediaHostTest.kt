package com.paos.phoneagent.receipt

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.*
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import com.paos.protocol.lowerHex
import com.paos.transport.binder.ReceiptImageContract
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowApplicationPackageManager
import org.robolectric.shadows.ShadowSigningInfo
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

private const val AGENT = "com.paos.phoneagent"
private const val CAMERA = "com.paos.camera"
private const val GALLERY = "com.paos.gallery"

/** Synthetic Android package inventory, grant and input stream. Real parsing, hashing and bitmap codecs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, shadows = [ReceiptMediaHostTest.Senders::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReceiptMediaHostTest {
    @Implements(className = "android.app.ApplicationPackageManager", isInAndroidSdk = false)
    class Senders : ShadowApplicationPackageManager() {
        var version = 1L
        var foreign = false

        @Implementation
        override fun getPackageInfo(pkg: String, flags: Int): PackageInfo {
            if (pkg !in listOf(CAMERA, GALLERY, AGENT) || flags != PackageManager.GET_SIGNING_CERTIFICATES)
                return super.getPackageInfo(pkg, flags)
            return PackageInfo().apply {
                packageName = pkg
                lastUpdateTime = version
                applicationInfo = ApplicationInfo().apply { packageName = pkg; uid = 1001 }
                signingInfo = SigningInfo().also {
                    val cert = if (pkg == AGENT || !foreign) 1 else 2
                    Shadow.extract<ShadowSigningInfo>(it).setSignatures(arrayOf(Signature(byteArrayOf(cert.toByte()))))
                }
            }
        }
    }

    private val uri = Uri.parse("content://media/external/images/media/123")
    private val pin = MessageDigest.getInstance("SHA-256").digest(byteArrayOf(1)).lowerHex()

    @Test fun signedCameraAndGalleryOnlyOneTemporaryReference() {
        val intent = Intent("com.paos.action.REVIEW_RECEIPT").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = ClipData.newRawUri(null, uri)
        val activity = Robolectric.buildActivity(Activity::class.java, intent).setup().get()
        val pm = Shadow.extract<Senders>(activity.packageManager)
        val caller = shadowOf(activity)
        caller.setCallingPackage("com.paos.notes")
        assertNull(ReceiptImageContract.readLaunch(activity, pin))
        for (pkg in listOf(CAMERA, GALLERY)) {
            caller.setCallingPackage(pkg)
            val selected = checkNotNull(ReceiptImageContract.readLaunch(activity, pin))
            assertEquals(uri, selected.uri)
            assertTrue(selected.current(activity, pin))
            pm.version++
            assertFalse(selected.current(activity, pin))
            pm.foreign = true
            assertNull(ReceiptImageContract.readLaunch(activity, pin))
            pm.foreign = false
        }
        activity.intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertNull(ReceiptImageContract.readLaunch(activity, pin))
        activity.intent.flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        activity.intent.clipData!!.addItem(ClipData.Item(uri))
        assertNull(ReceiptImageContract.readLaunch(activity, pin))
    }

    @Test fun readScopeDigestReplacementAndRevoke() = runBlocking {
        var granted = false
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun checkUriPermission(target: Uri, pid: Int, uid: Int, modeFlags: Int): Int =
                if (granted && target == uri && modeFlags == Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        }
        var bytes = pixels()
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) { bytes.inputStream() }
        assertNull(ReceiptSource.fromPicker(Uri.parse("file:///private")))
        val source = checkNotNull(ReceiptSource.fromPicker(uri))
        assertFalse(source.ref.contains(uri.toString()))
        assertNull(source.preview(context))
        granted = true
        val image = checkNotNull(source.preview(context))
        assertTrue(image.current(context))
        assertEquals(MessageDigest.getInstance("SHA-256").digest(bytes).lowerHex(), image.digest)
        assertNotNull(image.jpeg())
        bytes += 0.toByte()
        assertFalse(image.current(context))
        val newImage = checkNotNull(ReceiptSource.fromPicker(uri)?.preview(context))
        assertNotEquals(source.ref, newImage.source.ref)
        granted = false
        assertFalse(newImage.current(context))
    }

    @Test fun malformedInputRejectedAndTransparentPixelsFlattened() {
        assertNull(receiptBitmap(byteArrayOf(1, 2, 3)))
        val bitmap = checkNotNull(receiptBitmap(pixels()))
        assertTrue(bitmap.width <= 1920)
        assertEquals(Color.WHITE, bitmap.getPixel(0, 0))
    }

    @Test fun longReceiptDoesNotLoseHalfItsHeightAtSamplerBoundary() {
        for (height in listOf(1920,1928,3840,3848,7680)) {
            val source = Bitmap.createBitmap(640,height,Bitmap.Config.ARGB_8888)
            val bytes = ByteArrayOutputStream().also {
                check(source.compress(Bitmap.CompressFormat.PNG,100,it))
            }.toByteArray()
            source.recycle()
            val preview = checkNotNull(receiptBitmap(bytes))
            assertEquals(1920,preview.height)
            assertTrue(kotlin.math.abs(preview.width - 1920f*640/height) <= 1)
            preview.recycle()
        }
    }

    private fun pixels(): ByteArray = ByteArrayOutputStream().use { out ->
        Bitmap.createBitmap(3000, 64, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, out)
        out.toByteArray()
    }
}
