package com.drift.recorder.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Synthesizes crisp, gentle Ding (start/resume) and Dong (pause/stop) chimes in pure PCM.
 * Plays over connected Bluetooth headphones, wired headsets, or device speaker with zero assets.
 */
object AudioCuePlayer {

    private const val SAMPLE_RATE = 16_000

    /** Rising two-note chime (A5 -> D6) played when recording starts or resumes. */
    suspend fun playDing() = withContext(Dispatchers.IO) {
        val pcm = concat(
            synthTone(freqHz = 880.0, durationMs = 75, gain = 0.28f),
            synthSilence(durationMs = 15),
            synthTone(freqHz = 1174.66, durationMs = 135, gain = 0.30f)
        )
        playPcm(pcm)
    }

    /** Falling two-note chime (E5 -> A4) played when recording pauses or finishes. */
    suspend fun playDong() = withContext(Dispatchers.IO) {
        val pcm = concat(
            synthTone(freqHz = 659.25, durationMs = 85, gain = 0.28f),
            synthSilence(durationMs = 20),
            synthTone(freqHz = 440.0, durationMs = 175, gain = 0.30f)
        )
        playPcm(pcm)
    }

    private suspend fun playPcm(samples: ShortArray) {
        val byteLen = samples.size * 2
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(byteLen, 4096))
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
        }.getOrNull() ?: return

        try {
            track.write(samples, 0, samples.size)
            track.play()
            val durationMs = (samples.size * 1000L) / SAMPLE_RATE
            delay(durationMs + 40L)
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    private fun synthTone(freqHz: Double, durationMs: Int, gain: Float): ShortArray {
        val count = (SAMPLE_RATE * durationMs) / 1000
        val out = ShortArray(count)
        val attackSamples = maxOf(1, (SAMPLE_RATE * 10) / 1000)
        val releaseSamples = maxOf(1, (SAMPLE_RATE * 45) / 1000)

        for (i in 0 until count) {
            val env = when {
                i < attackSamples -> 0.5 * (1.0 - cos(PI * i / attackSamples))
                i > count - releaseSamples -> {
                    val rem = (count - 1 - i).coerceAtLeast(0)
                    0.5 * (1.0 - cos(PI * rem / releaseSamples))
                }
                else -> 1.0
            }
            val t = i.toDouble() / SAMPLE_RATE
            // Fundamental + soft 2nd harmonic for bell-like chime clarity in earbuds
            val wave = 0.85 * sin(2.0 * PI * freqHz * t) + 0.15 * sin(4.0 * PI * freqHz * t)
            out[i] = (wave * env * gain * Short.MAX_VALUE).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
        return out
    }

    private fun synthSilence(durationMs: Int): ShortArray =
        ShortArray((SAMPLE_RATE * durationMs) / 1000)

    private fun concat(vararg parts: ShortArray): ShortArray {
        val total = parts.sumOf { it.size }
        val result = ShortArray(total)
        var offset = 0
        for (p in parts) {
            p.copyInto(result, destinationOffset = offset)
            offset += p.size
        }
        return result
    }
}
