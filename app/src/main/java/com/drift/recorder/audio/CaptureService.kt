package com.drift.recorder.audio

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaMetadata
import android.media.MediaRecorder
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.StatFs
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import com.drift.recorder.MainActivity
import com.drift.recorder.ai.ChargingTranscriptionWorker
import com.drift.recorder.ai.LocalSpeechEngine
import com.drift.recorder.ai.ModelDownloader
import com.drift.recorder.ai.PendingUtterance
import com.drift.recorder.ai.TranscriptChunk
import com.drift.recorder.ai.TranscriptValidator
import com.drift.recorder.data.DriftDao
import com.drift.recorder.data.DriftDatabase
import com.drift.recorder.data.DriftSettingsStore
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.data.SegmentEntity
import com.drift.recorder.data.SyncStatus
import com.drift.recorder.data.TranscriptionStatus
import com.drift.recorder.security.CryptoAudioStore
import com.drift.recorder.sync.CloudSyncWorker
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
    val hasActiveSession: Boolean = false,
    val isRecording: Boolean = false,
    val isPausedByUser: Boolean = false,
    val isPausedByFocus: Boolean = false,
    val isSpeechActive: Boolean = false,
    val isChargeOnlyMode: Boolean = true,
    val headsetButtonArmed: Boolean = false,
    val rmsAmplitude: Float = 0f,
    val elapsedMs: Long = 0L,
    val speechSavedMs: Long = 0L,
    val inputLabel: String = "PHONE MIC",
    val statusNote: String? = null,
    val chunks: List<TranscriptChunk> = emptyList()
)

class CaptureService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val binder = LocalBinder()

    private lateinit var cryptoStore: CryptoAudioStore
    private lateinit var speechEngine: LocalSpeechEngine
    private lateinit var modelDownloader: ModelDownloader
    private lateinit var settingsStore: DriftSettingsStore
    private lateinit var inputRouter: AudioInputRouter
    private lateinit var audioManager: AudioManager
    private lateinit var dao: DriftDao

    private var mediaSession: MediaSession? = null
    private var recordJob: Job? = null
    private var sttJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var focusRequest: AudioFocusRequest? = null
    private val pendingRouteReset = AtomicBoolean(false)
    private val sessionStopRequested = AtomicBoolean(false)
    private val finishInProgress = AtomicBoolean(false)
    private var lastMediaButtonToggleMs = 0L

    private val _state = MutableStateFlow(CaptureState())
    val state: StateFlow<CaptureState> = _state.asStateFlow()

    inner class LocalBinder : Binder() {
        fun getService(): CaptureService = this@CaptureService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    // Prevent Android from restarting a microphone FGS in the background after process death
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_PAUSE -> togglePauseResume()
            ACTION_FINISH_SESSION -> finishSession()
            Intent.ACTION_MEDIA_BUTTON -> handleMediaButtonIntent(intent)
        }
        return START_NOT_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        cryptoStore = CryptoAudioStore.get(this)
        modelDownloader = ModelDownloader(this)
        settingsStore = DriftSettingsStore(this)
        speechEngine = LocalSpeechEngine(modelDownloader.modelsDir)
        dao = DriftDatabase.get(this).dao()
        audioManager = getSystemService(AudioManager::class.java)

        inputRouter = AudioInputRouter(this) {
            if (_state.value.hasActiveSession && !_state.value.isPausedByUser) {
                pendingRouteReset.set(true)
            }
        }
        inputRouter.startMonitoring()

        serviceScope.launch {
            inputRouter.activeInput.collect { source ->
                _state.update { it.copy(inputLabel = source.label) }
            }
        }

        serviceScope.launch {
            settingsStore.settings.collect { s ->
                _state.update { it.copy(isChargeOnlyMode = s.transcribeOnlyWhenCharging) }
            }
        }

        initMediaSession()
    }

    private fun initMediaSession() {
        val session = MediaSession(this, "DriftCaptureSession")
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, "Drift")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "Audio Capture")
                .build()
        )
        val mediaBtnIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, CaptureService::class.java).setAction(Intent.ACTION_MEDIA_BUTTON),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        session.setMediaButtonReceiver(mediaBtnIntent)
        session.setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                return handleMediaButtonIntent(mediaButtonIntent) ||
                    super.onMediaButtonEvent(mediaButtonIntent)
            }

            // Bluetooth AVRCP headsets with no A2DP music stream routinely send onPlay()
            // even when pressing the single action button to PAUSE an active recording.
            override fun onPlay() {
                handleHeadphoneToggle()
            }

            override fun onPause() {
                handleHeadphoneToggle()
            }

            override fun onStop() {
                finishSession()
            }
        })
        mediaSession = session
    }

    private fun handleMediaButtonIntent(mediaButtonIntent: Intent): Boolean {
        val event: KeyEvent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            @Suppress("DEPRECATION")
            mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
        }
        if (event == null) return false

        val isSupportedKey = when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_HEADSETHOOK -> true
            else -> false
        }
        if (!isSupportedKey) return false

        // Consume both ACTION_DOWN and ACTION_UP so events never leak to Spotify/YouTube Music
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            handleHeadphoneToggle()
        }
        return true
    }

    private fun handleHeadphoneToggle() {
        val now = System.currentTimeMillis()
        val action = resolveHeadphoneButtonAction(
            hasActiveSession = _state.value.hasActiveSession,
            isPausedByUser = _state.value.isPausedByUser,
            lastToggleMs = lastMediaButtonToggleMs,
            nowMs = now
        ) ?: return
        lastMediaButtonToggleMs = now

        when (action) {
            HeadphoneAction.START -> startCapture()
            HeadphoneAction.PAUSE, HeadphoneAction.RESUME -> togglePauseResume()
        }
    }

    private fun updateMediaSessionPlaybackState(recording: Boolean, active: Boolean) {
        val session = mediaSession ?: return
        val pbState = when {
            !active -> PlaybackState.STATE_STOPPED
            recording -> PlaybackState.STATE_PLAYING
            else -> PlaybackState.STATE_PAUSED
        }
        val state = PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_STOP
            )
            .setState(pbState, PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (recording) 1f else 0f)
            .build()
        session.setPlaybackState(state)
        session.isActive = active
        _state.update { it.copy(headsetButtonArmed = active) }
    }

    private fun promoteForeground(text: String, isPaused: Boolean) {
        val notification = buildNotification(text = text, isPaused = isPaused)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(101, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(101, notification)
        }
    }

    @SuppressLint("MissingPermission")
    fun startCapture() {
        if (_state.value.hasActiveSession) {
            if (_state.value.isPausedByUser) togglePauseResume()
            return
        }

        // Always promote foreground immediately when invoked after startForegroundService()
        // so Android 12-15 never raises ForegroundServiceDidNotStartInTimeException.
        val currentSettings = settingsStore.current
        val chargeOnly = currentSettings.transcribeOnlyWhenCharging
        promoteForeground(
            text = if (chargeOnly) "Recording · Transcribes when plugged in" else "Listening & transcribing locally...",
            isPaused = false
        )

        if (!hasSufficientStorage()) {
            _state.update { it.copy(statusNote = "Low storage (<150 MB free)") }
            cleanupAfterSessionEnd()
            return
        }
        if (!modelDownloader.areModelsReady()) {
            _state.update { it.copy(statusNote = "Download local English AI models first") }
            cleanupAfterSessionEnd()
            return
        }

        // Request Audio Focus & arm MediaSession for Bluetooth/wired headphone button
        requestAudioFocus()
        acquireWakeLock()
        updateMediaSessionPlaybackState(recording = true, active = true)

        val sessionId = UUID.randomUUID().toString()
        val startTime = System.currentTimeMillis()
        pendingRouteReset.set(false)
        sessionStopRequested.set(false)
        finishInProgress.set(false)

        val utteranceQueue = Channel<PendingUtterance>(
            capacity = 64,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )

        _state.update {
            it.copy(
                hasActiveSession = true,
                isRecording = true,
                isPausedByUser = false,
                isPausedByFocus = false,
                isChargeOnlyMode = chargeOnly,
                elapsedMs = 0L,
                speechSavedMs = 0L,
                statusNote = null,
                chunks = emptyList()
            )
        }

        recordJob = serviceScope.launch {
            val timelineEntries = mutableListOf<Pair<Long, Long>>()
            var speechSavedMs = 0L

            try {
                // Play Ding BEFORE engaging Bluetooth SCO / starting mic so it sounds crisp and isn't recorded.
                // Re-assert MediaSession right after USAGE_MEDIA audio so Android pins Drift at the top
                // of the Bluetooth AVRCP media button stack.
                if (currentSettings.audioCuesEnabled) {
                    AudioCuePlayer.playDing()
                }
                updateMediaSessionPlaybackState(recording = true, active = true)

                dao.upsertRecording(
                    RecordingEntity(
                        id = sessionId,
                        title = "Session ${SimpleDateFormat("MMM d, HH:mm", Locale.US).format(startTime)}",
                        createdAtMs = startTime,
                        durationMs = 0L,
                        speechDurationMs = 0L,
                        inputSource = _state.value.inputLabel,
                        transcriptionStatus = TranscriptionStatus.RECORDING
                    )
                )

                if (chargeOnly) {
                    // All-day mode: load ONLY 640 KB Silero VAD; keep Parakeet + Speaker models unloaded!
                    speechEngine.initializeVadOnly()
                    speechEngine.resetSessionState(currentSettings.expectedSpeakers)
                    _state.update { it.copy(statusNote = null) }
                } else {
                    speechEngine.initializeRecognition(
                        enableSpeakerId = currentSettings.speakerIdEnabled,
                        useHeavyAsrModel = currentSettings.useHeavyAsrModel
                    )
                    speechEngine.resetSessionState(currentSettings.expectedSpeakers)
                    _state.update { it.copy(statusNote = null) }

                    sttJob = serviceScope.launch {
                        for (utterance in utteranceQueue) {
                            val chunk = speechEngine.transcribeUtterance(
                                utterance = utterance,
                                enableSpeakerId = settingsStore.current.speakerIdEnabled
                            ) ?: continue

                            _state.update { it.copy(chunks = it.chunks + chunk) }
                            dao.insertSegment(
                                SegmentEntity(
                                    recordingId = sessionId,
                                    timestampMs = chunk.timestampMs,
                                    wallClockMs = chunk.wallClockMs,
                                    speakerLabel = chunk.speakerLabel,
                                    originalText = chunk.originalText,
                                    isOverlapping = chunk.isOverlapping
                                )
                            )
                        }
                    }
                }

                val (_, encryptedStream) = cryptoStore.openEncryptedOutput(sessionId)
                try {
                    speechSavedMs = runCaptureLoop(
                        sessionId = sessionId,
                        startTime = startTime,
                        chargeOnly = chargeOnly,
                        trimSilence = currentSettings.trimSilenceDuringCapture,
                        encryptedOut = encryptedStream,
                        timelineEntries = timelineEntries,
                        utteranceQueue = utteranceQueue
                    )
                } finally {
                    withContext(NonCancellable) {
                        val totalElapsed = _state.value.elapsedMs
                        if (!chargeOnly) {
                            speechEngine.flushVad(speechSavedMs, System.currentTimeMillis())
                                .forEach { utteranceQueue.trySend(it) }
                        }
                        utteranceQueue.close()
                        runCatching { sttJob?.join() }
                        runCatching {
                            encryptedStream.flush()
                            encryptedStream.close()
                        }
                        cryptoStore.writeTimelineIndex(sessionId, timelineEntries)
                        inputRouter.releaseRouting()
                        releaseFocusAndWakeLock()

                        if (chargeOnly) {
                            dao.finalizeCapture(
                                id = sessionId,
                                durationMs = totalElapsed,
                                speechDurationMs = speechSavedMs,
                                status = TranscriptionStatus.PENDING_CHARGE
                            )
                            ChargingTranscriptionWorker.scheduleWhenCharging(applicationContext, settingsStore.current)
                            _state.update { it.copy(statusNote = null) }
                        } else {
                            dao.finalizeCapture(
                                id = sessionId,
                                durationMs = totalElapsed,
                                speechDurationMs = speechSavedMs,
                                status = TranscriptionStatus.TRANSCRIBING
                            )
                            speechEngine.releaseRecognitionOnly()
                            validateAndCleanLiveSession(sessionId, speechSavedMs, totalElapsed)
                        }
                    }
                }

                // If capture exited autonomously (e.g. low storage) without finishSession(), clean up FGS
                if (!finishInProgress.get()) {
                    withContext(NonCancellable) {
                        resetActiveUiState()
                        if (settingsStore.current.audioCuesEnabled) {
                            AudioCuePlayer.playDong()
                        }
                        cleanupAfterSessionEnd()
                    }
                }
            } catch (e: Exception) {
                utteranceQueue.close()
                withContext(NonCancellable) {
                    resetActiveUiState()
                    _state.update { it.copy(statusNote = "Capture error: ${e.message ?: "unknown"}") }
                    cleanupAfterSessionEnd()
                }
            }
        }
    }

    private fun resetActiveUiState() {
        _state.update {
            it.copy(
                hasActiveSession = false,
                isRecording = false,
                isPausedByUser = false,
                isPausedByFocus = false,
                rmsAmplitude = 0f,
                isSpeechActive = false
            )
        }
    }

    private suspend fun validateAndCleanLiveSession(
        sessionId: String,
        speechSavedMs: Long,
        totalElapsedMs: Long
    ) {
        val settings = settingsStore.current
        val persisted = dao.getSegmentsOnce(sessionId)
        val effectiveSpeech = if (speechSavedMs > 0L) speechSavedMs else totalElapsedMs
        val validation = TranscriptValidator.validate(persisted, effectiveSpeech)

        if (validation.isValid) {
            val freed = if (settings.autoDeleteAudioAfterValidation) {
                cryptoStore.deleteRecording(sessionId)
            } else {
                0L
            }
            dao.updateTranscriptionResult(
                id = sessionId,
                status = TranscriptionStatus.VERIFIED,
                summary = validation.summary,
                audioDeleted = freed > 0L,
                audioBytesFreed = freed,
                syncStatus = SyncStatus.PENDING_SYNC
            )
            if (settings.cloudSyncEnabled) {
                CloudSyncWorker.schedule(applicationContext, settings)
            }
            _state.update { it.copy(statusNote = null) }
        } else {
            dao.updateTranscriptionResult(
                id = sessionId,
                status = TranscriptionStatus.NEEDS_REVIEW,
                summary = validation.summary,
                audioDeleted = false,
                audioBytesFreed = 0L,
                syncStatus = SyncStatus.NOT_SYNCED
            )
            _state.update { it.copy(statusNote = null) }
        }
    }

    /**
     * Toggles Pause / Resume within the active session (invoked by headphone button OR UI button).
     * Audio cues (Dong on pause, Ding on resume) play synchronously inside the capture loop right
     * after BT SCO release / before BT SCO acquisition so they never collide with the mic route.
     */
    fun togglePauseResume() {
        val current = _state.value
        if (!current.hasActiveSession) {
            startCapture()
            return
        }

        val nowPaused = !current.isPausedByUser
        _state.update {
            it.copy(
                isPausedByUser = nowPaused,
                isRecording = !nowPaused,
                rmsAmplitude = if (nowPaused) 0f else it.rmsAmplitude,
                isSpeechActive = if (nowPaused) false else it.isSpeechActive,
                statusNote = null
            )
        }

        updateMediaSessionPlaybackState(recording = !nowPaused, active = true)
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(
            101,
            buildNotification(
                text = if (nowPaused) "Paused · tap headphone button to resume" else "Recording locally...",
                isPaused = nowPaused
            )
        )
    }

    /** Finishes and saves the active session cleanly (idempotent). */
    fun finishSession() {
        if (!finishInProgress.compareAndSet(false, true)) return
        val wasRecording = _state.value.isRecording
        sessionStopRequested.set(true)
        resetActiveUiState()
        val playCue = wasRecording && settingsStore.current.audioCuesEnabled
        serviceScope.launch {
            recordJob?.join()
            if (playCue) {
                AudioCuePlayer.playDong()
            }
            cleanupAfterSessionEnd()
            finishInProgress.set(false)
        }
    }

    private fun cleanupAfterSessionEnd() {
        updateMediaSessionPlaybackState(recording = false, active = false)
        releaseFocusAndWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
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
        chargeOnly: Boolean,
        trimSilence: Boolean,
        encryptedOut: OutputStream,
        timelineEntries: MutableList<Pair<Long, Long>>,
        utteranceQueue: Channel<PendingUtterance>
    ): Long {
        val chunkSamples = 512 // Exact 32ms window expected by Silero VAD
        val shortBuffer = ShortArray(chunkSamples)
        val floatBuffer = FloatArray(chunkSamples)
        val byteBuffer = ByteArray(chunkSamples * 2)

        val trimmer = SilenceTrimmer(trimEnabled = trimSilence)
        var lastStorageCheckMs = startTime

        var recorder: AudioRecord? = createAudioRecord(chunkSamples)
        recorder?.startRecording()

        try {
            while (serviceScope.isActive && !sessionStopRequested.get()) {
                val now = System.currentTimeMillis()
                if (now - lastStorageCheckMs >= 30_000L) {
                    lastStorageCheckMs = now
                    if (!hasSufficientStorage()) {
                        _state.update { it.copy(statusNote = "Stopped: low storage (<150 MB)") }
                        sessionStopRequested.set(true)
                        break
                    }
                }

                // Pause handling: release mic + Bluetooth SCO FIRST, then play Dong cleanly
                val paused = _state.value.isPausedByUser || _state.value.isPausedByFocus
                if (paused) {
                    if (recorder != null) {
                        runCatching { recorder.stop(); recorder.release() }
                        recorder = null
                        inputRouter.releaseRouting()
                        trimmer.resetBurstState()
                        if (_state.value.isPausedByUser && settingsStore.current.audioCuesEnabled) {
                            AudioCuePlayer.playDong()
                        }
                    }
                    delay(100L)
                    continue
                } else if (recorder == null) {
                    // Resumed from pause -> play Ding cleanly BEFORE acquiring BT SCO / mic
                    if (settingsStore.current.audioCuesEnabled) {
                        AudioCuePlayer.playDing()
                    }
                    recorder = createAudioRecord(chunkSamples)
                    recorder.startRecording()
                }

                // Hot-swap AudioRecord within the same session if headset disconnects
                if (pendingRouteReset.compareAndSet(true, false)) {
                    runCatching { recorder?.stop(); recorder?.release() }
                    recorder = createAudioRecord(chunkSamples)
                    recorder.startRecording()
                }

                val activeRecorder = recorder ?: continue
                val read = activeRecorder.read(shortBuffer, 0, chunkSamples)
                if (read <= 0) continue

                ByteBuffer.wrap(byteBuffer)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .asShortBuffer()
                    .put(shortBuffer, 0, read)

                var sumSq = 0.0
                for (i in 0 until read) {
                    val normalized = shortBuffer[i] / 32768f
                    floatBuffer[i] = normalized
                    sumSq += normalized * normalized
                }
                val rms = sqrt(sumSq / read).toFloat().coerceIn(0f, 1f)
                val wallNow = System.currentTimeMillis()
                val audioOffsetMs = trimmer.savedDurationMs
                val vadSamples = if (read == chunkSamples) floatBuffer else floatBuffer.copyOf(read)

                val (isSpeech, utterances) = speechEngine.acceptAudioForVad(vadSamples, audioOffsetMs, wallNow)
                if (!chargeOnly) {
                    utterances.forEach { utteranceQueue.trySend(it) }
                }

                val frameByteLen = read * 2
                val wroteFrame = trimmer.processFrame(
                    frameBytes = byteBuffer,
                    frameByteLen = frameByteLen,
                    rms = rms,
                    vadSpeech = isSpeech,
                    wallNowMs = wallNow,
                    onTimelineEntry = { offsetMs, wallMs ->
                        timelineEntries += offsetMs to wallMs
                    },
                    onWriteBytes = { bytes, len ->
                        encryptedOut.write(bytes, 0, len)
                    }
                )

                val savedMs = trimmer.savedDurationMs
                val activeElapsedMs = trimmer.inputDurationMs
                _state.update {
                    it.copy(
                        rmsAmplitude = if (wroteFrame) rms else rms * 0.15f,
                        isSpeechActive = wroteFrame,
                        elapsedMs = activeElapsedMs,
                        speechSavedMs = savedMs
                    )
                }
            }
        } finally {
            runCatching { recorder?.stop(); recorder?.release() }
        }
        return trimmer.savedDurationMs
    }

    private fun requestAudioFocus() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ->
                        _state.update { it.copy(isPausedByFocus = true) }
                    AudioManager.AUDIOFOCUS_GAIN ->
                        _state.update { it.copy(isPausedByFocus = false) }
                    AudioManager.AUDIOFOCUS_LOSS -> finishSession()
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
        focusRequest = null
        if (wakeLock?.isHeld == true) wakeLock?.release()
    }

    private fun hasSufficientStorage(): Boolean {
        val stat = StatFs(filesDir.path)
        val availableMb = (stat.availableBlocksLong * stat.blockSizeLong) / (1024 * 1024)
        return availableMb > 150
    }

    private fun buildNotification(text: String, isPaused: Boolean): Notification {
        val channelId = "drift_capture_channel"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "Drift Audio Capture", NotificationManager.IMPORTANCE_LOW)
        )

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val toggleIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CaptureService::class.java).setAction(ACTION_TOGGLE_PAUSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val finishIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, CaptureService::class.java).setAction(ACTION_FINISH_SESSION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("Drift")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openAppIntent)
            .addAction(0, if (isPaused) "Resume" else "Pause", toggleIntent)
            .addAction(0, "Finish & Save", finishIntent)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        sessionStopRequested.set(true)
        recordJob?.cancel()
        mediaSession?.release()
        mediaSession = null
        releaseFocusAndWakeLock()
        inputRouter.stopMonitoring()
        speechEngine.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    enum class HeadphoneAction { START, PAUSE, RESUME }

    companion object {
        const val ACTION_TOGGLE_PAUSE = "com.drift.recorder.ACTION_TOGGLE_PAUSE"
        const val ACTION_FINISH_SESSION = "com.drift.recorder.ACTION_FINISH_SESSION"
        const val HEADPHONE_DEBOUNCE_MS = 450L

        /**
         * Resolves any single-button Bluetooth/wired headphone media event (PLAY, PAUSE,
         * PLAY_PAUSE, or HEADSETHOOK) into a debounced START / PAUSE / RESUME transition.
         * Because Bluetooth headsets with no A2DP music stream routinely emit KEYCODE_MEDIA_PLAY
         * on every button tap, pressing while recording always PAUSES cleanly.
         */
        fun resolveHeadphoneButtonAction(
            hasActiveSession: Boolean,
            isPausedByUser: Boolean,
            lastToggleMs: Long,
            nowMs: Long
        ): HeadphoneAction? {
            if (nowMs - lastToggleMs < HEADPHONE_DEBOUNCE_MS) return null
            return when {
                !hasActiveSession -> HeadphoneAction.START
                isPausedByUser -> HeadphoneAction.RESUME
                else -> HeadphoneAction.PAUSE
            }
        }
    }
}
