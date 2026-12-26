package com.paos.alarm.ring

import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/** One non-musical pulse and a quiet interval. A static AudioTrack repeats this small PCM buffer. */
internal object OfflineBeep {
    const val SAMPLE_RATE = 16_000
    private const val HZ = 880
    private const val ON_FRAMES = SAMPLE_RATE / 3
    private const val EDGE_FRAMES = SAMPLE_RATE / 100

    fun pcm(): ShortArray {
        val samples = ShortArray(SAMPLE_RATE)
        for (index in 0 until ON_FRAMES) {
            val edge = minOf(index, ON_FRAMES - index - 1, EDGE_FRAMES) / EDGE_FRAMES.toDouble()
            val pulse = sin(2.0 * PI * HZ * index / SAMPLE_RATE)
            samples[index] = (pulse * edge * 16_000).roundToInt().toShort()
        }
        return samples
    }
}
