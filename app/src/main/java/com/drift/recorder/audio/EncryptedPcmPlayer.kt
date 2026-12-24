package com.drift.recorder.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.drift.recorder.security.CryptoAudioStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

data class PlaybackState(
    val activeRecordingId: String? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L
)

/**
 * Zero-plaintext seekable audio player streaming Tink StreamingAead directly into AudioTrack.
 * All channel & AudioTrack lifecycle operations are serialized off the UI thread so concurrent
 * stop(), seekTo(), or togglePlayPause() never touch a released track or closed channel.
 */
class EncryptedPcmPlayer(private val cryptoStore: CryptoAudioStore) {

    // 16,000 samples/sec * 2 bytes per 16-bit mono sample = 32 bytes per millisecond
    private val bytesPerMs = 32L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opMutex = Mutex()

    private var playJob: Job? = null
    private var channel: SeekableByteChannel? = null
    private var track: AudioTrack? = null

    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    fun loadAndPlay(recordingId: String, durationMs: Long, startMs: Long = 0L) {
        scope.launch {
            opMutex.withLock {
                stopLocked()
                val ch = runCatching { cryptoStore.openSeekableDecryptedChannel(recordingId) }.getOrNull()
                    ?: return@withLock

                val channelSize = runCatching { ch.size() }.getOrDefault(0L)
                if (channelSize < 2L) {
                    runCatching { ch.close() }
                    return@withLock
                }

                val minBuf = AudioTrack.getMinBufferSize(
                    16_000,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(4096)

                val audioTrack = runCatching {
                    AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(16_000)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build()
                        )
                        .setBufferSizeInBytes(maxOf(minBuf * 2, 4096))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()
                }.getOrNull()

                if (audioTrack == null || audioTrack.state != AudioTrack.STATE_INITIALIZED) {
                    runCatching { audioTrack?.release() }
                    runCatching { ch.close() }
                    return@withLock
                }

                channel = ch
                track = audioTrack
                val channelMs = channelSize / bytesPerMs
                val totalMs = if (channelMs > 0L) channelMs else durationMs.coerceAtLeast(0L)
                val clampedStart = startMs.coerceIn(0L, totalMs)
                _state.value = PlaybackState(
                    activeRecordingId = recordingId,
                    isPlaying = true,
                    positionMs = clampedStart,
                    durationMs = totalMs
                )

                seekLocked(clampedStart)
                startLoopLocked()
            }
        }
    }

    fun togglePlayPause() {
        scope.launch {
            opMutex.withLock {
                val current = _state.value
                if (current.activeRecordingId == null || track == null || channel == null) return@withLock
                if (current.isPlaying) {
                    _state.update { it.copy(isPlaying = false) }
                    playJob?.cancelAndJoin()
                    playJob = null
                    runCatching { track?.pause() }
                } else {
                    _state.update { it.copy(isPlaying = true) }
                    startLoopLocked()
                }
            }
        }
    }

    fun seekTo(ms: Long) {
        scope.launch {
            opMutex.withLock {
                if (track == null || channel == null) return@withLock
                val clamped = ms.coerceIn(0L, _state.value.durationMs)
                val wasPlaying = _state.value.isPlaying
                _state.update { it.copy(isPlaying = false) }
                playJob?.cancelAndJoin()
                playJob = null
                runCatching {
                    track?.pause()
                    track?.flush()
                }
                seekLocked(clamped)
                _state.update { it.copy(positionMs = clamped, isPlaying = wasPlaying) }
                if (wasPlaying) startLoopLocked()
            }
        }
    }

    private fun seekLocked(ms: Long) {
        // Align to 2-byte PCM sample boundary
        val byteOffset = (ms * bytesPerMs) and -2L
        runCatching {
            val size = (channel?.size() ?: 0L) and -2L
            channel?.position(byteOffset.coerceAtMost(size))
        }
    }

    private fun startLoopLocked() {
        val activeChannel = channel ?: return
        val activeTrack = track ?: return

        playJob = scope.launch {
            runCatching { activeTrack.play() }.onFailure {
                _state.update { it.copy(isPlaying = false) }
                return@launch
            }
            val buf = ByteBuffer.allocate(4096)
            val pcmBytes = ByteArray(4096)

            while (isActive && _state.value.isPlaying) {
                buf.clear()
                val read = runCatching { activeChannel.read(buf) }.getOrDefault(-1)
                if (read <= 0) {
                    _state.update { it.copy(isPlaying = false, positionMs = 0L) }
                    runCatching { activeChannel.position(0L) }
                    runCatching { activeTrack.pause() }
                    break
                }
                val evenBytes = read and -2
                if (evenBytes <= 0) continue
                buf.flip()
                buf.get(pcmBytes, 0, evenBytes)
                val written = runCatching {
                    activeTrack.write(pcmBytes, 0, evenBytes, AudioTrack.WRITE_BLOCKING)
                }.getOrDefault(-1)
                if (written < 0) break

                val posMs = runCatching { activeChannel.position() / bytesPerMs }
                    .getOrDefault(_state.value.positionMs)
                _state.update { it.copy(positionMs = posMs) }
            }
        }
    }

    private suspend fun stopLocked() {
        _state.update { it.copy(isPlaying = false) }
        playJob?.cancelAndJoin()
        playJob = null
        track?.runCatching { stop(); release() }
        channel?.runCatching { close() }
        track = null
        channel = null
        _state.value = PlaybackState()
    }

    fun stop() {
        scope.launch {
            opMutex.withLock { stopLocked() }
        }
    }

    fun release() {
        scope.launch {
            opMutex.withLock { stopLocked() }
            scope.cancel()
        }
    }
}
