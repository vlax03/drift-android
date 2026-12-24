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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

data class PlaybackState(
    val activeRecordingId: String? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L
)

class EncryptedPcmPlayer(private val cryptoStore: CryptoAudioStore) {

    // 16,000 samples/sec * 2 bytes per 16-bit mono sample = 32 bytes per millisecond
    private val bytesPerMs = 32L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var playJob: Job? = null
    private var channel: SeekableByteChannel? = null
    private var track: AudioTrack? = null

    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    fun loadAndPlay(recordingId: String, durationMs: Long, startMs: Long = 0L) {
        stop()
        val ch = runCatching { cryptoStore.openSeekableDecryptedChannel(recordingId) }.getOrNull() ?: return
        channel = ch

        val minBuf = AudioTrack.getMinBufferSize(
            16_000,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )

        val audioTrack = AudioTrack.Builder()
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

        track = audioTrack
        val totalMs = if (durationMs > 0) durationMs else (runCatching { ch.size() / bytesPerMs }.getOrDefault(0L))
        _state.value = PlaybackState(recordingId, isPlaying = true, positionMs = startMs, durationMs = totalMs)

        seekInternal(startMs)
        startLoop()
    }

    fun togglePlayPause() {
        val current = _state.value
        if (current.activeRecordingId == null) return
        if (current.isPlaying) {
            playJob?.cancel()
            track?.pause()
            _state.update { it.copy(isPlaying = false) }
        } else {
            _state.update { it.copy(isPlaying = true) }
            startLoop()
        }
    }

    fun seekTo(ms: Long) {
        val clamped = ms.coerceIn(0L, _state.value.durationMs)
        val wasPlaying = _state.value.isPlaying
        playJob?.cancel()
        track?.pause()
        track?.flush()
        seekInternal(clamped)
        _state.update { it.copy(positionMs = clamped) }
        if (wasPlaying) startLoop()
    }

    private fun seekInternal(ms: Long) {
        // Align to 2-byte PCM sample boundary
        val byteOffset = (ms * bytesPerMs) and -2L
        runCatching {
            val size = channel?.size() ?: 0L
            channel?.position(byteOffset.coerceAtMost(size))
        }
    }

    private fun startLoop() {
        val activeChannel = channel ?: return
        val activeTrack = track ?: return

        playJob = scope.launch {
            activeTrack.play()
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
                buf.flip()
                buf.get(pcmBytes, 0, read)
                activeTrack.write(pcmBytes, 0, read)

                val posMs = runCatching { activeChannel.position() / bytesPerMs }.getOrDefault(_state.value.positionMs)
                _state.update { it.copy(positionMs = posMs) }
            }
        }
    }

    fun stop() {
        playJob?.cancel()
        track?.runCatching { stop(); release() }
        channel?.runCatching { close() }
        track = null
        channel = null
        _state.value = PlaybackState()
    }

    fun release() {
        stop()
        scope.cancel()
    }
}
