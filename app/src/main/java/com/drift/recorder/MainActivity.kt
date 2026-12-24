package com.drift.recorder

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.drift.recorder.ai.ChargingTranscriptionWorker
import com.drift.recorder.ai.ModelDownloader
import com.drift.recorder.audio.AudioCuePlayer
import com.drift.recorder.audio.CaptureService
import com.drift.recorder.audio.CaptureState
import com.drift.recorder.audio.EncryptedPcmPlayer
import com.drift.recorder.data.DriftDatabase
import com.drift.recorder.data.DriftSettingsStore
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.security.CryptoAudioStore
import com.drift.recorder.sync.CloudSyncWorker
import com.drift.recorder.sync.TranscriptExporter
import com.drift.recorder.ui.CaptureScreen
import com.drift.recorder.ui.DriftColors
import com.drift.recorder.ui.LibraryScreen
import com.drift.recorder.ui.SettingsScreen
import com.drift.recorder.update.AppUpdater
import com.drift.recorder.update.ReleaseInfo
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var captureService: CaptureService? = null
    private var isServiceBound = false
    private var stateCollectJob: Job? = null
    private var pendingStartCapture = false
    private val serviceState = MutableStateFlow(CaptureState())

    private lateinit var db: DriftDatabase
    private lateinit var settingsStore: DriftSettingsStore
    private lateinit var cryptoStore: CryptoAudioStore
    private lateinit var player: EncryptedPcmPlayer
    private lateinit var modelDownloader: ModelDownloader
    private lateinit var appUpdater: AppUpdater

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as CaptureService.LocalBinder).getService()
            captureService = svc
            isServiceBound = true
            stateCollectJob?.cancel()
            stateCollectJob = lifecycleScope.launch {
                svc.state.collect { serviceState.value = it }
            }
            if (pendingStartCapture) {
                pendingStartCapture = false
                svc.startCapture()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            stateCollectJob?.cancel()
            stateCollectJob = null
            captureService = null
            isServiceBound = false
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val micGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (micGranted) {
            startRecordingSafely()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        db = DriftDatabase.get(this)
        settingsStore = DriftSettingsStore(this)
        cryptoStore = CryptoAudioStore(this)
        player = EncryptedPcmPlayer(cryptoStore)
        modelDownloader = ModelDownloader(this)
        appUpdater = AppUpdater(this)

        val serviceIntent = Intent(this, CaptureService::class.java)
        isServiceBound = bindService(serviceIntent, connection, Context.BIND_AUTO_CREATE)

        setContent {
            DriftRootScreen()
        }
    }

    @Composable
    private fun DriftRootScreen() {
        val uiScope = rememberCoroutineScope()
        var activeTab by remember { mutableIntStateOf(0) }
        var searchQuery by remember { mutableStateOf("") }
        var selectedRecordingId by remember { mutableStateOf<String?>(null) }

        var modelsReady by remember { mutableStateOf(modelDownloader.areModelsReady()) }
        var isDownloadingModels by remember { mutableStateOf(false) }
        var modelStatusText by remember { mutableStateOf<String?>(null) }
        var modelProgress by remember { mutableFloatStateOf(0f) }

        var availableUpdate by remember { mutableStateOf<ReleaseInfo?>(null) }
        var isUpdating by remember { mutableStateOf(false) }

        val capture by serviceState.collectAsState()
        val playback by player.state.collectAsState()
        val settings by settingsStore.settings.collectAsState()

        val pendingChargeCount by db.dao().observePendingCount().collectAsState(initial = 0)
        val pendingSyncCount by db.dao().observePendingSyncCount().collectAsState(initial = 0)
        val totalBytesFreed by db.dao().observeTotalBytesFreed().collectAsState(initial = 0L)

        LaunchedEffect(Unit) {
            availableUpdate = appUpdater.checkForUpdate()
        }

        val recordings by remember(searchQuery) {
            if (searchQuery.isBlank()) db.dao().observeRecordings()
            else db.dao().searchRecordings(searchQuery)
        }.collectAsState(initial = emptyList())

        val selectedRecording: RecordingEntity? = remember(recordings, selectedRecordingId) {
            recordings.firstOrNull { it.id == selectedRecordingId }
        }

        LaunchedEffect(selectedRecording?.id, selectedRecording?.audioDeleted) {
            if (selectedRecording?.audioDeleted == true && playback.activeRecordingId == selectedRecording.id) {
                player.stop()
            }
        }

        val segments by remember(selectedRecording?.id) {
            selectedRecording?.let { db.dao().observeSegments(it.id) } ?: flowOf(emptyList())
        }.collectAsState(initial = emptyList())

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(DriftColors.CanvasWhite)
                .statusBarsPadding()
        ) {
            availableUpdate?.let { rel ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(DriftColors.IceWash)
                        .padding(horizontal = 20.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (isUpdating) "Downloading v${rel.versionName}..." else "Update v${rel.versionName} available",
                        color = DriftColors.InkBlack,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                    TextButton(
                        enabled = !isUpdating,
                        onClick = {
                            isUpdating = true
                            uiScope.launch {
                                runCatching {
                                    val apk = appUpdater.downloadAndVerifyApk(rel) {}
                                    appUpdater.triggerInstall(apk)
                                }
                                isUpdating = false
                            }
                        }
                    ) {
                        Text(
                            text = "UPDATE",
                            color = DriftColors.BlueInk,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            Box(modifier = Modifier.weight(1f)) {
                when (activeTab) {
                    0 -> CaptureScreen(
                        state = capture,
                        modelsReady = modelsReady,
                        isDownloadingModels = isDownloadingModels,
                        modelStatusText = modelStatusText,
                        modelProgress = modelProgress,
                        pendingChargeCount = pendingChargeCount,
                        onDownloadModels = {
                            isDownloadingModels = true
                            modelStatusText = "Starting model download..."
                            uiScope.launch {
                                runCatching {
                                    modelDownloader.downloadMissingModels { done, total, frac, name ->
                                        modelProgress = ((done + frac) / total.toFloat()).coerceIn(0f, 1f)
                                        modelStatusText = "Fetching $name ($done/$total)"
                                    }
                                    modelsReady = modelDownloader.areModelsReady()
                                    modelStatusText = null
                                }.onFailure { err ->
                                    modelStatusText = "Download failed: ${err.message}"
                                }
                                isDownloadingModels = false
                            }
                        },
                        onStartOrTogglePause = {
                            if (capture.hasActiveSession) {
                                captureService?.togglePauseResume()
                            } else {
                                requestPermissionsAndRecord()
                            }
                        },
                        onFinishSession = {
                            captureService?.finishSession()
                        }
                    )

                    1 -> LibraryScreen(
                        recordings = recordings,
                        selectedRecording = selectedRecording,
                        segments = segments,
                        playback = playback,
                        searchQuery = searchQuery,
                        onSearchChange = { searchQuery = it },
                        onSelectRecording = { rec ->
                            selectedRecordingId = rec.id
                            if (!rec.audioDeleted && cryptoStore.hasAudioFile(rec.id)) {
                                player.loadAndPlay(rec.id, rec.speechDurationMs.takeIf { it > 0 } ?: rec.durationMs, startMs = 0L)
                            } else {
                                player.stop()
                            }
                        },
                        onDeleteRecording = { rec ->
                            if (selectedRecordingId == rec.id) {
                                player.stop()
                                selectedRecordingId = null
                            }
                            lifecycleScope.launch {
                                db.dao().deleteRecording(rec.id)
                                cryptoStore.deleteRecording(rec.id)
                            }
                        },
                        onTogglePlay = { player.togglePlayPause() },
                        onSeek = { ms -> player.seekTo(ms) },
                        onTranscribeNow = {
                            ChargingTranscriptionWorker.runNow(this@MainActivity)
                        },
                        onRenameSpeaker = { recId, oldLabel, newLabel ->
                            lifecycleScope.launch {
                                db.dao().renameSpeaker(recId, oldLabel, newLabel)
                            }
                        },
                        onShareText = { rec, segs ->
                            TranscriptExporter.shareText(this@MainActivity, rec, segs)
                        },
                        onExportCsv = { rec, segs ->
                            TranscriptExporter.shareCsvFile(this@MainActivity, rec, segs)
                        }
                    )

                    else -> SettingsScreen(
                        settings = settings,
                        pendingChargeCount = pendingChargeCount,
                        pendingSyncCount = pendingSyncCount,
                        totalBytesFreed = totalBytesFreed,
                        onUpdateSettings = { transform ->
                            settingsStore.update(transform)
                            val updated = settingsStore.current
                            CloudSyncWorker.schedule(this@MainActivity, updated)
                            if (updated.transcribeOnlyWhenCharging && pendingChargeCount > 0) {
                                ChargingTranscriptionWorker.scheduleWhenCharging(this@MainActivity)
                            }
                        },
                        onTranscribeNow = {
                            ChargingTranscriptionWorker.runNow(this@MainActivity)
                        },
                        onSyncNow = {
                            CloudSyncWorker.syncNow(this@MainActivity, settingsStore.current)
                        },
                        onTestDingDong = {
                            uiScope.launch {
                                AudioCuePlayer.playDing()
                                delay(350L)
                                AudioCuePlayer.playDong()
                            }
                        }
                    )
                }
            }

            HorizontalDivider(color = DriftColors.Hairline, thickness = 1.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .height(52.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MinimalTabButton(
                    label = "CAPTURE",
                    selected = activeTab == 0,
                    modifier = Modifier.weight(1f),
                    onClick = { activeTab = 0 }
                )
                MinimalTabButton(
                    label = if (pendingChargeCount > 0) "LIBRARY ($pendingChargeCount)" else "LIBRARY",
                    selected = activeTab == 1,
                    modifier = Modifier.weight(1f),
                    onClick = { activeTab = 1 }
                )
                MinimalTabButton(
                    label = "SETTINGS",
                    selected = activeTab == 2,
                    modifier = Modifier.weight(1f),
                    onClick = { activeTab = 2 }
                )
            }
        }
    }

    @Composable
    private fun MinimalTabButton(
        label: String,
        selected: Boolean,
        modifier: Modifier = Modifier,
        onClick: () -> Unit
    ) {
        Column(
            modifier = modifier
                .fillMaxHeight()
                .clickable(onClick = onClick),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = label,
                color = if (selected) DriftColors.InkBlack else DriftColors.InkBlack.copy(alpha = 0.4f),
                fontSize = 11.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                letterSpacing = 1.2.sp
            )
            Spacer(Modifier.height(4.dp))
            Box(
                modifier = Modifier
                    .width(24.dp)
                    .height(2.dp)
                    .background(if (selected) DriftColors.AcousticBlue else DriftColors.CanvasWhite)
            )
        }
    }

    private fun requestPermissionsAndRecord() {
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }

        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isEmpty()) {
            startRecordingSafely()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startRecordingSafely() {
        if (!modelDownloader.areModelsReady()) return
        player.stop()
        val intent = Intent(this, CaptureService::class.java)
        ContextCompat.startForegroundService(this, intent)
        val svc = captureService
        if (svc != null) {
            svc.startCapture()
        } else {
            pendingStartCapture = true
        }
    }

    override fun onDestroy() {
        stateCollectJob?.cancel()
        player.release()
        if (isServiceBound) {
            isServiceBound = false
            runCatching { unbindService(connection) }
        }
        super.onDestroy()
    }
}
