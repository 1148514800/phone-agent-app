package com.paos.alarm.ring

import android.app.Application
import android.app.NotificationManager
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
    private val app: Application,
    private val sound: String?,
    private val preview: Boolean,
    private val gradual: Boolean,
    vibrating: Boolean,
    report: (AudioStatus) -> Unit,
    private val onClosed: () -> Unit
) : AudioDriver, AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val manager = app.getSystemService(AudioManager::class.java)
    private val playback = Playback(scope, this, vibrating, report)
    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(alarmAttributes)
        .setAcceptsDelayedFocusGain(!preview)
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener { change ->
            if (current === this) when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> playback.focus(Focus.GRANTED)
                AudioManager.AUDIOFOCUS_LOSS -> playback.focus(Focus.LOST)
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> playback.focus(Focus.INTERRUPTED)
            }
        }
        .build()
    private var media: MediaPlayer? = null
    private var track: AudioTrack? = null
    private var ramp: Job? = null
    private val maximum = if (preview) 0.35f else 1f
    private var volume = if (gradual) maximum * 0.12f else maximum

    override fun requestFocus() = when (manager?.requestAudioFocus(focusRequest)) {
        AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> Focus.GRANTED
        AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> Focus.DELAYED
        else -> Focus.DENIED
    }

    override fun muted(): Boolean = manager?.getStreamVolume(AudioManager.STREAM_ALARM) == 0 ||
        manager?.isStreamMute(AudioManager.STREAM_ALARM) == true ||
        app.getSystemService(NotificationManager::class.java)?.currentInterruptionFilter ==
            NotificationManager.INTERRUPTION_FILTER_NONE

    override fun prepareTone() {
        val uri = if (sound == null) RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            else AlarmTones.mediaUri(sound)
        if (uri == null) return playback.toneFailed()
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(openTone(uri)).use { descriptor ->
                        withContext(Dispatchers.Main.immediate) {
                            if (current === this@AlarmAudio && track == null) prepare(descriptor)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                playback.toneFailed()
            }
        }
    }

    private fun openTone(uri: Uri): AssetFileDescriptor? {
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
        player.setOnPreparedListener { if (media === it) playback.toneReady() }
        player.setOnErrorListener { failed, _, _ ->
            if (media === failed) playback.toneFailed()
            true
        }
        player.setOnCompletionListener { if (media === it) playback.toneFailed() }
        player.prepareAsync()
    }

    override fun prepareBeep() {
        releaseMedia()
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
    }

    override fun play() {
        updateVolume()
        val player = media
        if (player != null) player.start() else checkNotNull(track).let {
            it.play()
            check(it.playState == AudioTrack.PLAYSTATE_PLAYING)
        }
        if (gradual && ramp == null) ramp = scope.launch {
            repeat(60) {
                delay(if (preview) 50L else 500L)
                volume = maximum * (0.12f + 0.88f * (it + 1) / 60f)
                // An AudioTrack may die after play() succeeds. Surface failures during
                // the existing ramp without adding a background playback poll.
                runCatching { updateVolume() }.onFailure {
                    if (track != null) playback.beepFailed() else playback.toneFailed()
                }
            }
        }
    }

    override fun pause() {
        media?.pause()
        track?.pause()
    }

    private fun updateVolume() {
        media?.setVolume(volume, volume)
        track?.let { check(it.setVolume(volume) == AudioTrack.SUCCESS) }
    }

    private fun releaseMedia() {
        val old = media
        media = null
        runCatching { old?.release() }
    }

    override fun close() = playback.close()

    override fun release() {
        if (current !== this) return
        current = null
        scope.cancel()
        releaseMedia()
        runCatching { track?.release() }
        track = null
        runCatching { manager?.abandonAudioFocusRequest(focusRequest) }
        onClosed()
    }

    companion object {
        private var current: AlarmAudio? = null

        fun start(
            context: Context,
            sound: String?,
            gradual: Boolean,
            preview: Boolean = false,
            vibrating: Boolean = false,
            report: (AudioStatus) -> Unit = {},
            onClosed: () -> Unit = {}
        ): AlarmAudio? {
            if (preview && current?.preview == false) return null
            current?.close()
            val next = AlarmAudio(context.applicationContext as Application, sound, preview, gradual, vibrating, report, onClosed)
            current = next
            if (preview) next.scope.launch {
                delay(5_000L)
                next.close()
            }
            next.playback.start(useBeep = sound == AlarmTones.BEEP)
            return next.takeIf { current === it }
        }
    }
}
