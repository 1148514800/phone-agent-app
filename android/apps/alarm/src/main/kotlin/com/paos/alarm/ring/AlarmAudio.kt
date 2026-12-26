package com.paos.alarm.ring

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import androidx.annotation.MainThread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** UI-owned preview. A real ring preempts it; a preview can never interrupt a real ring. */
@MainThread
class AlarmSoundPreview(context: Context) : AutoCloseable {
    private val app = context.applicationContext
    private var session: AlarmAudio? = null
    private val active = MutableStateFlow(false)
    val playing: StateFlow<Boolean> = active

    fun play(sound: String?, gradual: Boolean = false) {
        stop()
        session = AlarmAudio.start(app, sound, gradual, preview = true, onClosed = { active.value = false })
        active.value = session != null
    }

    fun stop() {
        session?.close()
        session = null
    }

    override fun close() = stop()
}

internal val alarmAttributes: AudioAttributes
    get() = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

/**
 * MediaPlayer, AudioTrack and audio focus are owned by the main looper. The only potentially slow
 * provider lookup runs on IO. Neither a late descriptor nor a stale decoder callback can start audio.
 */
@MainThread
internal class AlarmAudio private constructor(
    app: Context,
    private val preview: Boolean,
    private val gradual: Boolean,
    private val onPlaying: () -> Unit,
    private val onClosed: () -> Unit
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val manager = app.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(alarmAttributes)
        .setAcceptsDelayedFocusGain(!preview)
        .setOnAudioFocusChangeListener { change ->
            if (current === this) when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> {
                    focused = true
                    if (ready) playReadySource()
                }
                AudioManager.AUDIOFOCUS_LOSS -> close()
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    focused = false
                    if (ready) runCatching { media?.pause(); track?.pause() }
                }
            }
        }
        .build()
    private var media: MediaPlayer? = null
    private var track: AudioTrack? = null
    private var watchdog: Job? = null
    private var ramp: Job? = null
    private var reported = false
    private var ready = false
    private var focused = false
    private val maximum = if (preview) 0.35f else 1f
    private var volume = if (gradual) maximum * 0.12f else maximum

    private fun begin(app: Context, sound: String?) {
        when (manager?.requestAudioFocus(focus)) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> focused = true
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> Unit
            else -> return close()
        }
        if (preview) scope.launch {
            delay(5_000L)
            close()
        }
        val uri = when (sound) {
            null -> RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            AlarmTones.BEEP -> null
            else -> AlarmTones.mediaUri(sound)
        } ?: return fallback()
        watchdog = scope.launch {
            delay(2_500L)
            if (!ready) fallback()
        }
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(openTone(app, uri)).use { descriptor ->
                        withContext(Dispatchers.Main.immediate) {
                            if (current === this@AlarmAudio && track == null) prepare(descriptor)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                fallback()
            }
        }
    }

    private fun openTone(app: Context, uri: Uri): AssetFileDescriptor? {
        if (!RingtoneManager.isDefault(uri)) return app.contentResolver.openAssetFileDescriptor(uri, "r")
        if (Build.VERSION.SDK_INT >= 29) return RingtoneManager.openDefaultRingtoneUri(app, uri)
        val source = RingtoneManager.getActualDefaultRingtoneUri(app, RingtoneManager.TYPE_ALARM) ?: return null
        return app.contentResolver.openAssetFileDescriptor(source, "r")
    }

    private fun prepare(descriptor: AssetFileDescriptor) {
        val player = MediaPlayer()
        media = player
        player.setAudioAttributes(alarmAttributes)
        player.setDataSource(descriptor)
        player.isLooping = true
        player.setOnPreparedListener { if (media === it) sourceReady() }
        player.setOnErrorListener { failed, _, _ ->
            if (media === failed) fallback()
            true
        }
        player.prepareAsync()
    }

    private fun fallback() {
        if (current !== this || track != null) return
        watchdog?.cancel()
        releaseMedia()
        runCatching {
            val samples = OfflineBeep.pcm()
            val beep = AudioTrack.Builder()
                .setAudioAttributes(alarmAttributes)
                .setAudioFormat(
                    AudioFormat.Builder().setSampleRate(OfflineBeep.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(samples.size * 2)
                .build()
            track = beep
            check(beep.write(samples, 0, samples.size) == samples.size)
            check(beep.setLoopPoints(0, samples.size, -1) == AudioTrack.SUCCESS)
            sourceReady()
        }.onFailure { close() }
    }

    private fun sourceReady() {
        watchdog?.cancel()
        ready = true
        if (focused) playReadySource()
    }

    private fun playReadySource() {
        runCatching {
            updateVolume()
            media?.start()
            track?.play()
            if (!reported) {
                reported = true
                onPlaying()
            }
            if (gradual && ramp == null) ramp = scope.launch {
                repeat(60) {
                    delay(if (preview) 50L else 500L)
                    volume = maximum * (0.12f + 0.88f * (it + 1) / 60f)
                    if (ready) runCatching { updateVolume() }
                }
            }
        }.onFailure { if (track == null) fallback() else close() }
    }

    private fun updateVolume() {
        media?.setVolume(volume, volume)
        track?.setVolume(volume)
    }

    private fun releaseMedia() {
        val old = media
        media = null
        ready = false
        runCatching { old?.release() }
    }

    override fun close() {
        if (current !== this) return
        current = null
        scope.cancel()
        releaseMedia()
        runCatching { track?.release() }
        track = null
        runCatching { manager?.abandonAudioFocusRequest(focus) }
        onClosed()
    }

    companion object {
        private var current: AlarmAudio? = null

        fun start(
            context: Context,
            sound: String?,
            gradual: Boolean,
            preview: Boolean = false,
            onPlaying: () -> Unit = {},
            onClosed: () -> Unit = {}
        ): AlarmAudio? {
            if (preview && current?.preview == false) return null
            current?.close()
            val next = AlarmAudio(context.applicationContext, preview, gradual, onPlaying, onClosed)
            current = next
            runCatching { next.begin(context.applicationContext, sound) }.onFailure { next.close() }
            return current
        }
    }
}
