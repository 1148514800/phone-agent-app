package com.paos.alarm.ring

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.provider.MediaStore.Audio.Media
import com.paos.alarm.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class AlarmTone(val id: String?, val title: String)

object AlarmTones {
    val DEFAULT: String? = null
    const val BEEP = "fallback"

    fun builtIns(context: Context): List<AlarmTone> = listOf(
        AlarmTone(DEFAULT, context.getString(R.string.ring_default_tone)),
        AlarmTone(BEEP, context.getString(R.string.ring_beep))
    )

    /** Use the device alarm library only. Never open remote URLs, filesystem paths or arbitrary providers. */
    internal fun mediaUri(id: String): Uri? {
        val uri = Uri.parse(id)
        return uri.takeIf {
            it.scheme == "content" && it.authority == MediaStore.AUTHORITY &&
                it.pathSegments.size == 4 && it.pathSegments[1] == "audio" &&
                it.pathSegments[2] == "media" && it.lastPathSegment?.toLongOrNull() != null
        }
    }

    suspend fun title(context: Context, id: String?): String = when (id) {
        null -> context.getString(R.string.ring_default_tone)
        BEEP -> context.getString(R.string.ring_beep)
        else -> withContext(Dispatchers.IO) {
            val uri = mediaUri(id)
            val name = if (uri == null) null else runCatching {
                context.contentResolver.query(uri, arrayOf(Media.TITLE), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            }.getOrNull()
            name?.takeIf { it.isNotBlank() } ?: context.getString(R.string.ring_tone_unavailable)
        }
    }

    suspend fun list(context: Context): List<AlarmTone> = withContext(Dispatchers.IO) {
        val tones = builtIns(context).toMutableList()
        // A missing or inaccessible external store must not suppress the device's built-in sounds.
        for (base in listOf(Media.INTERNAL_CONTENT_URI, Media.EXTERNAL_CONTENT_URI)) runCatching {
            context.contentResolver.query(
                base, arrayOf(Media._ID, Media.TITLE), "${Media.IS_ALARM} != 0", null, Media.TITLE
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val title = cursor.getString(1) ?: continue
                    val id = ContentUris.withAppendedId(base, cursor.getLong(0)).toString()
                    if (title.isNotBlank()) tones += AlarmTone(id, title)
                }
            }
        }
        tones.distinctBy { it.id }
    }
}
