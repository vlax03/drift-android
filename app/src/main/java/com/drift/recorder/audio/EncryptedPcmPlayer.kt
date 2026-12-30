package com.drift.recorder.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Build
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
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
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
 * Native Android MediaPlayer backed by Tink StreamingAead decryption:
 *
 * - Primary path: zero-disk-plaintext [MediaDataSource] wrapping [WavVirtualStream] so Android's
 *   MediaPlayer/AudioFlinger handles resampling (16 kHz -> 48 kHz for Bluetooth A2DP & speakers),
 *   volume, seeking, and completion natively with zero AudioTrack buffer cutoff bugs.
 * - Fallback path (for unusual OEM HALs where MediaDataSource fails): decrypts into a private
 *   cache file, binds MediaPlayer via FileDescriptor, and immediately unlinks the file while open.
 * - Resets Bluetooth communication routing (`clearCommunicationDevice`, `MODE_NORMAL`) before
 *   starting playback so audio routes cleanly to headphones or speakers right after recording.
 */
class EncryptedPcmPlayer(
    context: Context,
    private val cryptoStore: CryptoAudioStore
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val sampleRate = 16_000
    private val bytesPerMs = 32L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opMutex = Mutex()

    private var mediaPlayer: MediaPlayer? = null
    private var activeDataSource: MediaDataSource? = null
    private var activeFallbackFis: FileInputStream? = null
    private var progressJob: Job? = null
    private var focusRequest: AudioFocusRequest? = null

    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    fun loadAndPlay(recordingId: String, durationMs: Long, startMs: Long = 0L) {
        if (com.drift.recorder.ai.ModelManager.get(appContext).isBusy) {
            com.drift.recorder.data.DriftLog.w("Playback", "Blocked playback for rec=${com.drift.recorder.data.DriftLog.shortId(recordingId)}: model transfer active")
            return
        }
        scope.launch {
            opMutex.withLock {
                stopLocked()
                resetAudioRouteForMediaPlayback()

                // Retry briefly if CaptureService is still flushing/closing the final GCM block after SAVE
                var seekable: Pair<SeekableByteChannel, Long>? = null
                for (attempt in 0 until 5) {
                    seekable = tryOpenNonEmptySeekable(recordingId)
                    if (seekable != null) break
                    if (attempt < 4) delay(150L)
                }

                // Attempt 1: Native MediaPlayer + zero-disk EncryptedWavDataSource
                var preparedPlayer: MediaPlayer? = null
                var actualDurationMs = durationMs.coerceAtLeast(0L)
                var lastError: String? = null

                if (seekable != null) {
                    val (ch, pcmSize) = seekable
                    actualDurationMs = (pcmSize / bytesPerMs).coerceAtLeast(1L)
                    val virtualStream = WavVirtualStream(ch, pcmSize, sampleRate)
                    val dataSource = object : MediaDataSource() {
                        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
                            virtualStream.readAt(position, buffer, offset, size)

                        override fun getSize(): Long = virtualStream.totalSize

                        override fun close() {
                            virtualStream.close()
                        }
                    }

                    val attempt1 = runCatching {
                        buildMediaPlayer(recordingId).apply {
                            setDataSource(dataSource)
                            prepare()
                        }
                    }
                    if (attempt1.isSuccess) {
                        activeDataSource = dataSource
                        preparedPlayer = attempt1.getOrNull()
                    } else {
                        lastError = attempt1.exceptionOrNull()?.message
                        runCatching { dataSource.close() }
                    }
                }

                // Attempt 2: Fallback via unlinked private FileDescriptor WAV in cacheDir
                if (preparedPlayer == null) {
                    val fallback = runCatching { prepareUnlinkedFdFallback(recordingId) }
                    if (fallback.isSuccess) {
                        val (mp, fis, pcmBytes) = fallback.getOrThrow()
                        if (pcmBytes < 2L) {
                            runCatching { mp.release() }
                            runCatching { fis.close() }
                            _state.value = PlaybackState(
                                activeRecordingId = recordingId,
                                isPlaying = false,
                                positionMs = 0L,
                                durationMs = 0L,
                                errorMessage = "No speech audio saved (silence trimmed)"
                            )
                            return@withLock
                        }
                        activeFallbackFis = fis
                        preparedPlayer = mp
                        actualDurationMs = (pcmBytes / bytesPerMs).coerceAtLeast(1L)
                    } else {
                        lastError = fallback.exceptionOrNull()?.message ?: lastError
                    }
                }

                val mp = preparedPlayer
                if (mp == null) {
                    val msg = when {
                        !cryptoStore.hasAudioFile(recordingId) -> "Audio file missing"
                        lastError?.contains("empty", ignoreCase = true) == true -> "No speech audio saved (silence trimmed)"
                        else -> "Unable to play audio${lastError?.let { ": $it" } ?: ""}"
                    }
                    _state.value = PlaybackState(
                        activeRecordingId = recordingId,
                        isPlaying = false,
                        positionMs = 0L,
                        durationMs = durationMs.coerceAtLeast(0L),
                        errorMessage = msg
                    )
                    return@withLock
                }

                val mpDuration = runCatching { mp.duration.toLong() }.getOrDefault(0L)
                val finalDuration = if (mpDuration > 0L) mpDuration else actualDurationMs
                val clampedStart = startMs.coerceIn(0L, (finalDuration - 1L).coerceAtLeast(0L))

                mediaPlayer = mp
                requestAudioFocus()
                runCatching {
                    mp.setVolume(1.0f, 1.0f)
                    if (clampedStart > 0L) {
                        mp.seekTo(clampedStart.toInt())
                    }
                    mp.start()
                }.onFailure { err ->
                    stopLocked()
                    _state.value = PlaybackState(
                        activeRecordingId = recordingId,
                        isPlaying = false,
                        errorMessage = "Playback start failed: ${err.message ?: "error"}"
                    )
                    return@withLock
                }

                _state.value = PlaybackState(
                    activeRecordingId = recordingId,
                    isPlaying = true,
                    positionMs = clampedStart,
                    durationMs = finalDuration,
                    errorMessage = null
                )
                startProgressLoopLocked(recordingId, finalDuration)
            }
        }
    }

    fun togglePlayPause() {
        scope.launch {
            opMutex.withLock {
                val current = _state.value
                val recId = current.activeRecordingId ?: return@withLock
                val mp = mediaPlayer
                if (mp == null) {
                    scope.launch { loadAndPlay(recId, current.durationMs, current.positionMs) }
                    return@withLock
                }

                if (current.isPlaying) {
                    runCatching { mp.pause() }
                    progressJob?.cancelAndJoin()
                    progressJob = null
                    val pos = runCatching { mp.currentPosition.toLong() }.getOrDefault(current.positionMs)
                    abandonAudioFocus()
                    _state.update { it.copy(isPlaying = false, positionMs = pos) }
                } else {
                    resetAudioRouteForMediaPlayback()
                    requestAudioFocus()
                    val resumeAt = if (current.positionMs >= current.durationMs && current.durationMs > 0L) {
                        0L
                    } else {
                        current.positionMs.coerceIn(0L, current.durationMs)
                    }
                    val ok = runCatching {
                        if (resumeAt == 0L) mp.seekTo(0)
                        mp.setVolume(1.0f, 1.0f)
                        mp.start()
                    }.isSuccess
                    if (!ok) {
                        scope.launch { loadAndPlay(recId, current.durationMs, resumeAt) }
                        return@withLock
                    }
                    _state.update { it.copy(isPlaying = true, positionMs = resumeAt, errorMessage = null) }
                    startProgressLoopLocked(recId, current.durationMs)
                }
            }
        }
    }

    fun seekTo(ms: Long) {
        scope.launch {
            opMutex.withLock {
                val current = _state.value
                val recId = current.activeRecordingId ?: return@withLock
                val mp = mediaPlayer
                if (mp == null) {
                    scope.launch { loadAndPlay(recId, current.durationMs, ms) }
                    return@withLock
                }
                val clamped = ms.coerceIn(0L, current.durationMs)
                runCatching { mp.seekTo(clamped.toInt()) }
                _state.update { it.copy(positionMs = clamped, errorMessage = null) }
            }
        }
    }

    private fun tryOpenNonEmptySeekable(recordingId: String): Pair<SeekableByteChannel, Long>? {
        val ch = runCatching { cryptoStore.openSeekableDecryptedChannel(recordingId) }.getOrNull()
            ?: return null
        val size = runCatching { ch.size() }.getOrDefault(0L)
        if (size < 2L) {
            runCatching { ch.close() }
            return null
        }
        return ch to size
    }

    private fun buildMediaPlayer(recordingId: String): MediaPlayer = MediaPlayer().apply {
        setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        setOnCompletionListener {
            scope.launch {
                opMutex.withLock {
                    if (_state.value.activeRecordingId == recordingId) {
                        progressJob?.cancel()
                        progressJob = null
                        runCatching { mediaPlayer?.seekTo(0) }
                        abandonAudioFocus()
                        _state.update { it.copy(isPlaying = false, positionMs = 0L) }
                    }
                }
            }
        }
        setOnErrorListener { _, what, extra ->
            scope.launch {
                opMutex.withLock {
                    if (_state.value.activeRecordingId == recordingId) {
                        progressJob?.cancel()
                        progressJob = null
                        abandonAudioFocus()
                        _state.update {
                            it.copy(
                                isPlaying = false,
                                errorMessage = "Playback error ($what/$extra)"
                            )
                        }
                    }
                }
            }
            true
        }
    }

    private fun prepareUnlinkedFdFallback(recordingId: String): Triple<MediaPlayer, FileInputStream, Long> {
        val tmpDir = File(appContext.cacheDir, "playback_tmp").apply { mkdirs() }
        // Clean any leftovers
        tmpDir.listFiles()?.forEach { runCatching { it.delete() } }
        val tmpWav = File(tmpDir, "active.wav")

        // Stream directly to disk in 16 KB chunks (O(1) RAM) instead of buffering the entire
        // recording into Java heap via ByteArrayOutputStream (which can OOM on 1-hour files).
        var totalWritten = 0L
        var carryByte: Byte? = null
        FileOutputStream(tmpWav).use { out ->
            // Write placeholder 44-byte WAV header first
            out.write(WavVirtualStream.buildWavHeader(0L, sampleRate))
            cryptoStore.openDecryptedInput(recordingId).use { input ->
                val buf = ByteArray(16_384)
                val pairBuf = ByteArray(2)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    var offset = 0
                    var remaining = n
                    if (carryByte != null) {
                        pairBuf[0] = carryByte!!
                        pairBuf[1] = buf[0]
                        out.write(pairBuf, 0, 2)
                        totalWritten += 2L
                        carryByte = null
                        offset = 1
                        remaining -= 1
                    }
                    val evenLen = remaining and -2
                    if (evenLen > 0) {
                        out.write(buf, offset, evenLen)
                        totalWritten += evenLen.toLong()
                    }
                    if (remaining > evenLen) {
                        carryByte = buf[offset + evenLen]
                    }
                }
            }
        }

        if (totalWritten < 2L) {
            runCatching { tmpWav.delete() }
            error("Audio file is empty")
        }

        // Patch final WAV header with exact aligned PCM byte length
        java.io.RandomAccessFile(tmpWav, "rw").use { raf ->
            raf.seek(0L)
            raf.write(WavVirtualStream.buildWavHeader(totalWritten, sampleRate))
        }

        val fis = FileInputStream(tmpWav)
        // Unlink immediately so zero plaintext file exists on disk while the open FD plays
        runCatching { tmpWav.delete() }

        val mp = buildMediaPlayer(recordingId)
        try {
            mp.setDataSource(fis.fd)
            mp.prepare()
            return Triple(mp, fis, totalWritten)
        } catch (e: Exception) {
            runCatching { mp.release() }
            runCatching { fis.close() }
            throw e
        }
    }

    private fun startProgressLoopLocked(recordingId: String, totalMs: Long) {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (isActive && _state.value.isPlaying && _state.value.activeRecordingId == recordingId) {
                val mp = mediaPlayer ?: break
                val pos = runCatching { mp.currentPosition.toLong() }.getOrDefault(-1L)
                if (pos >= 0L) {
                    _state.update { it.copy(positionMs = pos.coerceIn(0L, totalMs.coerceAtLeast(pos))) }
                }
                delay(100L)
            }
        }
    }

    private fun resetAudioRouteForMediaPlayback() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            }
            if (am.mode != AudioManager.MODE_NORMAL) {
                am.mode = AudioManager.MODE_NORMAL
            }
        }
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
        progressJob?.cancelAndJoin()
        progressJob = null
        mediaPlayer?.runCatching {
            if (isPlaying) stop()
            reset()
            release()
        }
        mediaPlayer = null
        activeDataSource?.runCatching { close() }
        activeDataSource = null
        activeFallbackFis?.runCatching { close() }
        activeFallbackFis = null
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
