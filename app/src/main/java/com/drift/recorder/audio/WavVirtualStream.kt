package com.drift.recorder.audio

import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SeekableByteChannel
import kotlin.math.min

/**
 * Pure-Kotlin virtual 16 kHz 16-bit mono WAV stream backed directly by a seekable Tink
 * decrypting channel. Prepends a 44-byte RIFF/WAVE header in memory so Android's native
 * MediaPlayer can play, resample (e.g. to 48 kHz for Bluetooth A2DP), and seek encrypted
 * PCM audio with zero plaintext ever written to disk.
 */
class WavVirtualStream(
    private val pcmChannel: SeekableByteChannel,
    pcmByteSize: Long,
    sampleRate: Int = 16_000
) : Closeable {

    private val lock = Any()
    private val safePcmSize: Long = pcmByteSize.coerceAtLeast(0L) and -2L
    private val header: ByteArray = buildWavHeader(safePcmSize, sampleRate)

    val totalSize: Long = HEADER_SIZE + safePcmSize

    fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size <= 0) return 0
        if (position < 0L || position >= totalSize) return -1

        synchronized(lock) {
            var remaining = min(size.toLong(), totalSize - position).toInt()
            var curPos = position
            var dstOffset = offset
            var totalRead = 0

            // 1. Serve any bytes overlapping the virtual 44-byte WAV header
            if (curPos < HEADER_SIZE && remaining > 0) {
                val hdrStart = curPos.toInt()
                val hdrCopy = min(remaining, HEADER_SIZE - hdrStart)
                System.arraycopy(header, hdrStart, buffer, dstOffset, hdrCopy)
                curPos += hdrCopy
                dstOffset += hdrCopy
                remaining -= hdrCopy
                totalRead += hdrCopy
            }

            // 2. Serve remaining bytes from the encrypted PCM channel
            if (remaining > 0 && curPos >= HEADER_SIZE) {
                val pcmPos = curPos - HEADER_SIZE
                pcmChannel.position(pcmPos)
                val dstBuf = ByteBuffer.wrap(buffer, dstOffset, remaining)
                var zeroRetries = 0
                while (dstBuf.hasRemaining()) {
                    val n = pcmChannel.read(dstBuf)
                    if (n < 0) break
                    if (n == 0) {
                        zeroRetries += 1
                        if (zeroRetries >= MAX_ZERO_RETRIES) break
                    } else {
                        zeroRetries = 0
                        totalRead += n
                    }
                }
            }

            return if (totalRead == 0) -1 else totalRead
        }
    }

    override fun close() {
        synchronized(lock) {
            runCatching { pcmChannel.close() }
        }
    }

    companion object {
        const val HEADER_SIZE = 44
        private const val MAX_ZERO_RETRIES = 12

        fun buildWavHeader(pcmByteSize: Long, sampleRate: Int = 16_000): ByteArray {
            val dataSize = pcmByteSize.coerceIn(0L, 0x7FFF_FF00L).toInt()
            val riffSize = 36 + dataSize
            return ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(riffSize)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)                // PCM fmt chunk size
                putShort(1)               // AudioFormat = 1 (linear PCM)
                putShort(1)               // NumChannels = 1 (mono)
                putInt(sampleRate)        // SampleRate = 16000 Hz
                putInt(sampleRate * 2)    // ByteRate = SampleRate * NumChannels * BitsPerSample/8
                putShort(2)               // BlockAlign = NumChannels * BitsPerSample/8
                putShort(16)              // BitsPerSample = 16
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataSize)
            }.array()
        }
    }
}
