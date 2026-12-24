package com.drift.recorder.audio

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.StatFs
import androidx.core.app.NotificationCompat
import com.drift.recorder.ai.LocalSpeechEngine
import com.drift.recorder.ai.ModelDownloader
import com.drift.recorder.ai.PendingUtterance
import com.drift.recorder.ai.TranscriptChunk
import com.drift.recorder.data.DriftDao
import com.drift.recorder.data.DriftDatabase
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.data.SegmentEntity
import com.drift.recorder.security.CryptoAudioStore
import com.google.mlkit.nl.translate.TranslateLanguage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

data class CaptureState(
    val isRecording: Boolean = false,
    val isPausedByFocus: Boolean = false,
    val isSpeechActive: Boolean = false,
    val rmsAmplitude: Float = 0f,
    val elapsedMs: Long = 0L,
    val inputLabel: String = "PHONE MIC",
    val targetLanguageCode: String? = TranslateLanguage.SPANISH,
    val statusNote: String? = null,
    val chunks: List<TranscriptChunk> = emptyList()
)

class CaptureService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val binder = LocalBinder()

    private lateinit var cryptoStore: CryptoAudioStore
    private lateinit var speechEngine: LocalSpeechEngine
    private lateinit var modelDownloader: ModelDownloader
    private lateinit var inputRouter: AudioInputRouter
    private lateinit var audioManager: AudioManager
    private lateinit var dao: DriftDao

    private var recordJob: Job? = null
    private var sttJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var focusRequest: AudioFocusRequest? = null
    private val pendingRouteReset = AtomicBoolean(false)

    private val _state = MutableStateFlow(CaptureState())
    val state: StateFlow<CaptureState> = _state.asStateFlow()

    inner class LocalBinder : Binder() {
        fun getService(): CaptureService = this@CaptureService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    // Prevent Android from restarting a microphone FGS in the background after process death
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onCreate() {
        super.onCreate()
        cryptoStore = CryptoAudioStore(this)
        modelDownloader = ModelDownloader(this)
        speechEngine = LocalSpeechEngine(modelDownloader.modelsDir)
        dao = DriftDatabase.get(this).dao()
        audioManager = getSystemService(AudioManager::class.java)

        inputRouter = AudioInputRouter(this) {
            if (_state.value.isRecording) {
                pendingRouteReset.set(true)
            }
        }
        inputRouter.startMonitoring()

        serviceScope.launch {
            inputRouter.activeInput.collect { source ->
                _state.update { it.copy(inputLabel = source.label) }
            }
        }
    }

    fun setTargetLanguage(code: String?) {
        speechEngine.targetLanguageCode = code
        _state.update { it.copy(targetLanguageCode = code) }
    }

    @SuppressLint("MissingPermission")
    fun startCapture() {
        if (_state.value.isRecording) return
        if (!hasSufficientStorage()) {
            _state.update { it.copy(statusNote = "Low storage (<150 MB free)") }
            stopSelf()
            return
        }
        if (!modelDownloader.areModelsReady()) {
            _state.update { it.copy(statusNote = "Download local AI models first") }
            stopSelf()
            return
        }

        // 1. Promote to Foreground Service FIRST (required for API 35+ audio focus)
        val notification = buildNotification("Listening locally...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(101, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(101, notification)
        }

        // 2. Request Audio Focus so incoming calls pause capture cleanly
        requestAudioFocus()
        acquireWakeLock()

        val sessionId = UUID.randomUUID().toString()
        val startTime = System.currentTimeMillis()
        pendingRouteReset.set(false)

        val utteranceQueue = Channel<PendingUtterance>(
            capacity = 64,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )

        _state.update {
            it.copy(
                isRecording = true,
                isPausedByFocus = false,
                elapsedMs = 0L,
                statusNote = "Initializing local speech engine...",
                chunks = emptyList()
            )
        }

        recordJob = serviceScope.launch {
            try {
                dao.upsertRecording(
                    RecordingEntity(
                        id = sessionId,
                        title = "Session ${SimpleDateFormat("MMM d, HH:mm", Locale.US).format(startTime)}",
                        createdAtMs = startTime,
                        durationMs = 0L,
                        inputSource = _state.value.inputLabel
                    )
                )

                speechEngine.initialize()
                _state.update { it.copy(statusNote = null) }

                // Dedicated consumer keeps Moonshine decode and ML Kit downloads off the AudioRecord loop
                sttJob = serviceScope.launch {
                    for (utterance in utteranceQueue) {
                        val chunk = speechEngine.transcribeAndTranslate(utterance) { note ->
                            _state.update { it.copy(statusNote = note) }
                        } ?: continue

                        _state.update { it.copy(chunks = it.chunks + chunk) }
                        dao.insertSegment(
                            SegmentEntity(
                                recordingId = sessionId,
                                timestampMs = chunk.timestampMs,
                                originalText = chunk.originalText,
                                translatedText = chunk.translatedText,
                                detectedLang = chunk.detectedLang
                            )
                        )
                    }
                }

                val (_, encryptedStream) = cryptoStore.openEncryptedOutput(sessionId)
                try {
                    runCaptureLoop(sessionId, startTime, encryptedStream, utteranceQueue)
                } finally {
                    withContext(NonCancellable) {
                        val elapsed = _state.value.elapsedMs
                        speechEngine.flushVad(elapsed).forEach { utteranceQueue.trySend(it) }
                        utteranceQueue.close()
                        runCatching { sttJob?.join() }
                        runCatching {
                            encryptedStream.flush()
                            encryptedStream.close()
                        }
                        dao.updateDuration(sessionId, elapsed)
                        inputRouter.releaseRouting()
                    }
                }
            } catch (e: Exception) {
                utteranceQueue.close()
                withContext(NonCancellable) {
                    _state.update { it.copy(statusNote = "Capture error: ${e.message ?: "unknown"}") }
                    stopCapture()
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(chunkSamples: Int): AudioRecord {
        val sampleRate = 16_000
        val channelMask = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, encoding)
            .coerceAtLeast(chunkSamples * 2)

        val preferredDevice = inputRouter.activateBluetoothRouteIfNeeded()
        val recorder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .setEncoding(encoding)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf * 2, chunkSamples * 4))
            .build()
            .apply {
                if (preferredDevice != null) {
                    this.preferredDevice = preferredDevice
                }
            }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            error("Microphone initialization failed")
        }
        return recorder
    }

    private suspend fun runCaptureLoop(
        sessionId: String,
        startTime: Long,
        encryptedOut: OutputStream,
        utteranceQueue: Channel<PendingUtterance>
    ) {
        val chunkSamples = 512 // Exact 32ms window expected by Silero VAD
        val shortBuffer = ShortArray(chunkSamples)
        val floatBuffer = FloatArray(chunkSamples)
        val byteBuffer = ByteArray(chunkSamples * 2)

        var recorder = createAudioRecord(chunkSamples)
        var lastStorageCheckMs = startTime
        recorder.startRecording()

        try {
            while (serviceScope.isActive && _state.value.isRecording) {
                val now = System.currentTimeMillis()
                if (now - lastStorageCheckMs >= 30_000L) {
                    lastStorageCheckMs = now
                    if (!hasSufficientStorage()) {
                        _state.update { it.copy(statusNote = "Stopped: low storage (<150 MB)") }
                        stopCapture()
                        break
                    }
                }

                // Hot-swap AudioRecord within the same session if headset disconnects
                if (pendingRouteReset.compareAndSet(true, false)) {
                    runCatching { recorder.stop(); recorder.release() }
                    recorder = createAudioRecord(chunkSamples)
                    recorder.startRecording()
                    val marker = TranscriptChunk(
                        timestampMs = now - startTime,
                        originalText = "[Switched to ${_state.value.inputLabel}]",
                        translatedText = null,
                        detectedLang = "en"
                    )
                    _state.update { it.copy(chunks = it.chunks + marker) }
                    serviceScope.launch {
                        dao.insertSegment(
                            SegmentEntity(
                                recordingId = sessionId,
                                timestampMs = marker.timestampMs,
                                originalText = marker.originalText,
                                translatedText = null,
                                detectedLang = marker.detectedLang
                            )
                        )
                    }
                }

                if (_state.value.isPausedByFocus) {
                    delay(150)
                    continue
                }

                val read = recorder.read(shortBuffer, 0, chunkSamples)
                if (read > 0) {
                    ByteBuffer.wrap(byteBuffer)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .asShortBuffer()
                        .put(shortBuffer, 0, read)
                    encryptedOut.write(byteBuffer, 0, read * 2)

                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val normalized = shortBuffer[i] / 32768f
                        floatBuffer[i] = normalized
                        sumSq += normalized * normalized
                    }
                    val rms = sqrt(sumSq / read).toFloat().coerceIn(0f, 1f)
                    val elapsed = System.currentTimeMillis() - startTime
                    // Slice array on partial reads so stale trailing samples never reach VAD
                    val vadSamples = if (read == chunkSamples) floatBuffer else floatBuffer.copyOf(read)

                    val (isSpeech, utterances) = speechEngine.acceptAudioForVad(vadSamples, elapsed)
                    utterances.forEach { utteranceQueue.trySend(it) }

                    _state.update {
                        it.copy(
                            rmsAmplitude = if (isSpeech) rms else rms * 0.15f,
                            isSpeechActive = isSpeech,
                            elapsedMs = elapsed
                        )
                    }
                }
            }
        } finally {
            runCatching { recorder.stop(); recorder.release() }
        }
    }

    fun stopCapture() {
        _state.update { it.copy(isRecording = false, rmsAmplitude = 0f, isSpeechActive = false) }
        recordJob?.cancel()
        releaseFocusAndWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun requestAudioFocus() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ->
                        _state.update { it.copy(isPausedByFocus = true) }
                    AudioManager.AUDIOFOCUS_GAIN ->
                        _state.update { it.copy(isPausedByFocus = false) }
                    AudioManager.AUDIOFOCUS_LOSS -> stopCapture()
                }
            }
            .build()
        focusRequest = req
        audioManager.requestAudioFocus(req)
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Drift::CaptureWakeLock").apply {
            acquire(2 * 60 * 60 * 1000L) // Hard 2-hour safety cap
        }
    }

    private fun releaseFocusAndWakeLock() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        if (wakeLock?.isHeld == true) wakeLock?.release()
    }

    private fun hasSufficientStorage(): Boolean {
        val stat = StatFs(filesDir.path)
        val availableMb = (stat.availableBlocksLong * stat.blockSizeLong) / (1024 * 1024)
        return availableMb > 150
    }

    private fun buildNotification(text: String): Notification {
        val channelId = "drift_capture_channel"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "Drift Audio Capture", NotificationManager.IMPORTANCE_LOW)
        )
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("Drift")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopCapture()
        inputRouter.stopMonitoring()
        speechEngine.release()
        serviceScope.cancel()
        super.onDestroy()
    }
}
