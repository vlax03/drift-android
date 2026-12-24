package com.drift.recorder.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import com.drift.recorder.security.CryptoAudioStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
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
    val durationMs: Long = 0L,
    val errorMessage: String? = null
)

/**
 * Zero-plaintext seekable audio player streaming Tink StreamingAead directly into AudioTrack.
 *
 * Key guarantees:
 * - Requests transient media AudioFocus and abandons it on pause/stop/EOF.
 * - Handles Tink StreamingAeadSeekableDecryptingChannel partial/0-byte reads properly (only <0 is EOF).
 * - Drains AudioTrack cleanly on EOF via stop() + playbackHeadPosition wait so short clips and
 *   recording tails are NEVER cut off prematurely by pause().
 * - Tracks live playhead position from AudioTrack.playbackHeadPosition (actual heard audio).
 * - Automatically retries briefly if a recording file is still flushing right after SAVE, and
 *   falls back to sequential decrypted streaming if seekable channel open fails.
 */
class EncryptedPcmPlayer(
    context: Context,
    private val cryptoStore: CryptoAudioStore
) {
    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)
    private val sampleRate = 16_000
    // 16,000 samples/sec * 2 bytes per 16-bit mono sample = 32 bytes per millisecond
    private val bytesPerMs = 32L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opMutex = Mutex()

    private var playJob: Job? = null
    private var channel: SeekableByteChannel? = null
    private var track: AudioTrack? = null
    private var focusRequest: AudioFocusRequest? = null
    private var currentStartMs: Long = 0L

    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    fun loadAndPlay(recordingId: String, durationMs: Long, startMs: Long = 0L) {
        scope.launch {
            opMutex.withLock {
                stopLocked()

                // Retry once after a short delay in case CaptureService is literally finishing
                // closing the final Tink GCM segment milliseconds after the user tapped SAVE.
                var ch = openChannelOrNull(recordingId)
                if (ch == null) {
                    delay(200L)
                    ch = openChannelOrNull(recordingId)
                }

                if (ch == null) {
                    // Fallback: play sequentially via StreamingAead InputStream
                    playSequentialFallbackLocked(recordingId, durationMs, startMs)
                    return@withLock
                }

                val channelSize = runCatching { ch.size() }.getOrDefault(0L)
                if (channelSize < 2L) {
                    runCatching { ch.close() }
                    _state.value = PlaybackState(
                        activeRecordingId = recordingId,
                        isPlaying = false,
                        positionMs = 0L,
                        durationMs = 0L,
                        errorMessage = "No speech audio saved (silence trimmed)"
                    )
                    return@withLock
                }

                val audioTrack = createAudioTrack()
                if (audioTrack == null) {
                    runCatching { ch.close() }
                    _state.value = PlaybackState(
                        activeRecordingId = recordingId,
                        isPlaying = false,
                        errorMessage = "Audio output unavailable"
                    )
                    return@withLock
                }

                channel = ch
                track = audioTrack
                val channelMs = channelSize / bytesPerMs
                val totalMs = if (channelMs > 0L) channelMs else durationMs.coerceAtLeast(0L)
                val clampedStart = startMs.coerceIn(0L, totalMs)
                currentStartMs = clampedStart

                _state.value = PlaybackState(
                    activeRecordingId = recordingId,
                    isPlaying = true,
                    positionMs = clampedStart,
                    durationMs = totalMs,
                    errorMessage = null
                )

                seekLocked(clampedStart)
                startSeekableLoopLocked(recordingId, totalMs)
            }
        }
    }

    fun togglePlayPause() {
        scope.launch {
            opMutex.withLock {
                val current = _state.value
                val recId = current.activeRecordingId ?: return@withLock
                if (current.isPlaying) {
                    _state.update { it.copy(isPlaying = false) }
                    playJob?.cancelAndJoin()
                    playJob = null
                    runCatching {
                        track?.pause()
                        track?.flush()
                    }
                    // Align channel to the actual heard position so resume picks up smoothly
                    val resumeMs = _state.value.positionMs.coerceIn(0L, current.durationMs)
                    currentStartMs = resumeMs
                    seekLocked(resumeMs)
                    abandonAudioFocus()
                } else {
                    if (channel == null || track == null) {
                        // Re-open cleanly if prior playback used sequential fallback or released track
                        val resumeAt = current.positionMs.takeIf { it < current.durationMs } ?: 0L
                        scope.launch { loadAndPlay(recId, current.durationMs, resumeAt) }
                        return@withLock
                    }
                    val resumeAt = if (current.positionMs >= current.durationMs && current.durationMs > 0L) {
                        0L
                    } else {
                        current.positionMs.coerceIn(0L, current.durationMs)
                    }
                    currentStartMs = resumeAt
                    seekLocked(resumeAt)
                    runCatching { track?.flush() }
                    _state.update { it.copy(isPlaying = true, positionMs = resumeAt, errorMessage = null) }
                    startSeekableLoopLocked(recId, current.durationMs)
                }
            }
        }
    }

    fun seekTo(ms: Long) {
        scope.launch {
            opMutex.withLock {
                val current = _state.value
                val recId = current.activeRecordingId ?: return@withLock
                if (track == null || channel == null) {
                    scope.launch { loadAndPlay(recId, current.durationMs, ms) }
                    return@withLock
                }
                val clamped = ms.coerceIn(0L, current.durationMs)
                val wasPlaying = current.isPlaying
                _state.update { it.copy(isPlaying = false) }
                playJob?.cancelAndJoin()
                playJob = null
                runCatching {
                    track?.pause()
                    track?.flush()
                }
                currentStartMs = clamped
                seekLocked(clamped)
                _state.update { it.copy(positionMs = clamped, isPlaying = wasPlaying, errorMessage = null) }
                if (wasPlaying) {
                    startSeekableLoopLocked(recId, current.durationMs)
                } else {
                    abandonAudioFocus()
                }
            }
        }
    }

    private fun openChannelOrNull(recordingId: String): SeekableByteChannel? =
        runCatching { cryptoStore.openSeekableDecryptedChannel(recordingId) }.getOrNull()

    private fun createAudioTrack(): AudioTrack? {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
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
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, 4096))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return null

        if (audioTrack.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { audioTrack.release() }
            return null
        }
        runCatching { audioTrack.setVolume(AudioTrack.getMaxVolume()) }
        return audioTrack
    }

    private fun seekLocked(ms: Long) {
        val ch = channel ?: return
        // Align to 2-byte PCM sample boundary
        val byteOffset = (ms * bytesPerMs) and -2L
        runCatching {
            val size = ch.size() and -2L
            ch.position(byteOffset.coerceAtMost(size))
        }
    }

    private fun startSeekableLoopLocked(recordingId: String, totalMs: Long) {
        val activeChannel = channel ?: return
        val activeTrack = track ?: return
        val startMsSnapshot = currentStartMs

        requestAudioFocus()
        playJob = scope.launch {
            runCatching {
                activeTrack.flush()
                activeTrack.play()
            }.onFailure {
                abandonAudioFocus()
                _state.update { it.copy(isPlaying = false, errorMessage = "Could not start playback") }
                return@launch
            }

            val headStart = runCatching { activeTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)
            var framesWritten = 0L
            val readBuf = ByteBuffer.allocate(4096)
            val pcmBytes = ByteArray(4098)
            var carryByte: Byte? = null
            var reachedEof = false

            try {
                while (isActive && _state.value.isPlaying) {
                    val read = readChannelWithZeroRetry(activeChannel, readBuf)
                    if (read < 0) {
                        reachedEof = true
                        break
                    }
                    if (read == 0) {
                        // Channel returned 0 repeatedly without EOF; stop safely
                        reachedEof = true
                        break
                    }

                    readBuf.flip()
                    var outLen = 0
                    if (carryByte != null) {
                        pcmBytes[0] = carryByte
                        carryByte = null
                        outLen = 1
                    }
                    readBuf.get(pcmBytes, outLen, read)
                    val totalAvail = outLen + read
                    val evenBytes = totalAvail and -2
                    if (totalAvail > evenBytes) {
                        carryByte = pcmBytes[evenBytes]
                    }
                    if (evenBytes <= 0) continue

                    val written = runCatching {
                        activeTrack.write(pcmBytes, 0, evenBytes, AudioTrack.WRITE_BLOCKING)
                    }.getOrDefault(-1)
                    if (written < 0) {
                        _state.update { it.copy(isPlaying = false, errorMessage = "Audio write error") }
                        break
                    }
                    framesWritten += (written / 2)

                    val heardFrames = currentHeardFrames(activeTrack, headStart)
                    val heardMs = (startMsSnapshot + (heardFrames * 1000L) / sampleRate)
                        .coerceIn(0L, totalMs.coerceAtLeast(1L))
                    _state.update { it.copy(positionMs = heardMs) }
                }

                if (reachedEof && isActive && _state.value.isPlaying) {
                    // CRITICAL: Call stop() (NOT pause()!) so Android drains all buffered PCM to the speaker!
                    drainAudioTrackCleanly(
                        activeTrack = activeTrack,
                        headStart = headStart,
                        totalFramesWritten = framesWritten,
                        startMs = startMsSnapshot,
                        totalMs = totalMs
                    )
                    if (isActive && _state.value.activeRecordingId == recordingId) {
                        currentStartMs = 0L
                        runCatching { activeChannel.position(0L) }
                        runCatching { activeTrack.flush() }
                        _state.update { it.copy(isPlaying = false, positionMs = 0L) }
                    }
                }
            } catch (e: Exception) {
                if (isActive) {
                    _state.update { it.copy(isPlaying = false, errorMessage = "Playback failed: ${e.message ?: "error"}") }
                }
            } finally {
                if (!_state.value.isPlaying) {
                    abandonAudioFocus()
                }
            }
        }
    }

    /**
     * Fallback sequential decrypted playback via StreamingAead.newDecryptingStream() in case
     * random-access seekable decryption cannot open the file.
     */
    private suspend fun playSequentialFallbackLocked(
        recordingId: String,
        durationMs: Long,
        startMs: Long
    ) {
        val stream = runCatching { cryptoStore.openDecryptedInput(recordingId) }.getOrNull()
        if (stream == null) {
            _state.value = PlaybackState(
                activeRecordingId = recordingId,
                isPlaying = false,
                errorMessage = "Unable to open audio file"
            )
            return
        }

        val audioTrack = createAudioTrack()
        if (audioTrack == null) {
            runCatching { stream.close() }
            _state.value = PlaybackState(
                activeRecordingId = recordingId,
                isPlaying = false,
                errorMessage = "Audio output unavailable"
            )
            return
        }

        track = audioTrack
        val safeTotal = durationMs.coerceAtLeast(0L)
        val clampedStart = startMs.coerceIn(0L, safeTotal)
        currentStartMs = clampedStart
        _state.value = PlaybackState(
            activeRecordingId = recordingId,
            isPlaying = true,
            positionMs = clampedStart,
            durationMs = safeTotal,
            errorMessage = null
        )

        requestAudioFocus()
        playJob = scope.launch {
            try {
                stream.use { input ->
                    // Skip ahead to requested seek position
                    var toSkip = (clampedStart * bytesPerMs) and -2L
                    val skipBuf = ByteArray(4096)
                    while (toSkip > 0L && isActive && _state.value.isPlaying) {
                        val n = input.read(skipBuf, 0, minOf(toSkip, skipBuf.size.toLong()).toInt())
                        if (n <= 0) break
                        toSkip -= n
                    }

                    audioTrack.play()
                    val headStart = runCatching { audioTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)
                    var framesWritten = 0L
                    val buf = ByteArray(4096)
                    val outBuf = ByteArray(4098)
                    var carryByte: Byte? = null

                    while (isActive && _state.value.isPlaying) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue

                        var offset = 0
                        if (carryByte != null) {
                            outBuf[0] = carryByte
                            carryByte = null
                            offset = 1
                        }
                        System.arraycopy(buf, 0, outBuf, offset, n)
                        val total = offset + n
                        val evenBytes = total and -2
                        if (total > evenBytes) carryByte = outBuf[evenBytes]
                        if (evenBytes <= 0) continue

                        val written = audioTrack.write(outBuf, 0, evenBytes, AudioTrack.WRITE_BLOCKING)
                        if (written < 0) break
                        framesWritten += (written / 2)

                        val heardFrames = currentHeardFrames(audioTrack, headStart)
                        val heardMs = (clampedStart + (heardFrames * 1000L) / sampleRate)
                            .coerceAtLeast(0L)
                        _state.update {
                            it.copy(
                                positionMs = if (safeTotal > 0L) heardMs.coerceAtMost(safeTotal) else heardMs,
                                durationMs = maxOf(it.durationMs, heardMs)
                            )
                        }
                    }

                    if (framesWritten == 0L && isActive) {
                        _state.update {
                            it.copy(
                                isPlaying = false,
                                positionMs = 0L,
                                errorMessage = "No speech audio saved (silence trimmed)"
                            )
                        }
                    } else if (isActive && _state.value.isPlaying) {
                        drainAudioTrackCleanly(
                            activeTrack = audioTrack,
                            headStart = headStart,
                            totalFramesWritten = framesWritten,
                            startMs = clampedStart,
                            totalMs = maxOf(safeTotal, clampedStart + (framesWritten * 1000L) / sampleRate)
                        )
                        _state.update { it.copy(isPlaying = false, positionMs = 0L) }
                    }
                }
            } catch (e: Exception) {
                if (isActive) {
                    _state.update { it.copy(isPlaying = false, errorMessage = "Playback failed: ${e.message ?: "error"}") }
                }
            } finally {
                runCatching { audioTrack.stop(); audioTrack.release() }
                if (track === audioTrack) track = null
                abandonAudioFocus()
            }
        }
    }

    private suspend fun drainAudioTrackCleanly(
        activeTrack: AudioTrack,
        headStart: Long,
        totalFramesWritten: Long,
        startMs: Long,
        totalMs: Long
    ) {
        if (totalFramesWritten <= 0L) {
            runCatching { activeTrack.stop() }
            return
        }
        runCatching { activeTrack.stop() }
        val maxWaitMs = ((totalFramesWritten * 1000L) / sampleRate).coerceAtMost(4_000L) + 250L
        val deadline = System.currentTimeMillis() + maxWaitMs
        var lastHead = -1L
        var stalledChecks = 0

        while (System.currentTimeMillis() < deadline && _state.value.isPlaying) {
            val heard = currentHeardFrames(activeTrack, headStart)
            val heardMs = (startMs + (heard * 1000L) / sampleRate)
                .coerceIn(0L, totalMs.coerceAtLeast(1L))
            _state.update { it.copy(positionMs = heardMs) }
            if (heard >= totalFramesWritten) break
            if (heard == lastHead) {
                stalledChecks += 1
                if (stalledChecks >= 10) break // ~250ms with no head movement -> drained
            } else {
                stalledChecks = 0
                lastHead = heard
            }
            delay(25L)
        }
    }

    private fun currentHeardFrames(activeTrack: AudioTrack, headStart: Long): Long {
        val current = runCatching { activeTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL }
            .getOrDefault(headStart)
        return (current - headStart).coerceAtLeast(0L)
    }

    private fun requestAudioFocus() {
        val am = audioManager ?: return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS ||
                    change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                ) {
                    if (_state.value.isPlaying) togglePlayPause()
                }
            }
            .build()
        focusRequest = req
        runCatching { am.requestAudioFocus(req) }
    }

    private fun abandonAudioFocus() {
        val req = focusRequest ?: return
        focusRequest = null
        runCatching { audioManager?.abandonAudioFocusRequest(req) }
    }

    private suspend fun stopLocked() {
        _state.update { it.copy(isPlaying = false) }
        playJob?.cancelAndJoin()
        playJob = null
        track?.runCatching { stop(); release() }
        channel?.runCatching { close() }
        track = null
        channel = null
        currentStartMs = 0L
        abandonAudioFocus()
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

    companion object {
        /**
         * Reads from a SeekableByteChannel while retrying transient 0-byte reads (which Tink's
         * StreamingAeadSeekableDecryptingChannel can return while parsing headers or segments).
         * Returns -1 on true EOF, >0 on bytes read, or 0 if retries are exhausted.
         */
        fun readChannelWithZeroRetry(
            channel: SeekableByteChannel,
            buffer: ByteBuffer,
            maxZeroRetries: Int = 8
        ): Int {
            var retries = 0
            while (true) {
                buffer.clear()
                val n = channel.read(buffer)
                if (n != 0) return n
                retries += 1
                if (retries >= maxZeroRetries) return 0
            }
        }
    }
}
