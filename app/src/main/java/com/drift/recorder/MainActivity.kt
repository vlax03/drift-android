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
import com.drift.recorder.ai.ModelDownloader
import com.drift.recorder.audio.CaptureService
import com.drift.recorder.audio.CaptureState
import com.drift.recorder.audio.EncryptedPcmPlayer
import com.drift.recorder.data.DriftDatabase
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.security.CryptoAudioStore
import com.drift.recorder.ui.CaptureScreen
import com.drift.recorder.ui.DriftColors
import com.drift.recorder.ui.LibraryScreen
import com.drift.recorder.update.AppUpdater
import com.drift.recorder.update.ReleaseInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var captureService: CaptureService? = null
    private var pendingStartCapture = false
    private val serviceState = MutableStateFlow(CaptureState())

    private lateinit var db: DriftDatabase
    private lateinit var cryptoStore: CryptoAudioStore
    private lateinit var player: EncryptedPcmPlayer
    private lateinit var modelDownloader: ModelDownloader
    private lateinit var appUpdater: AppUpdater

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as CaptureService.LocalBinder).getService()
            captureService = svc
            lifecycleScope.launch {
                svc.state.collect { serviceState.value = it }
            }
            if (pendingStartCapture) {
                pendingStartCapture = false
                svc.startCapture()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            captureService = null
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
        cryptoStore = CryptoAudioStore(this)
        player = EncryptedPcmPlayer(cryptoStore)
        modelDownloader = ModelDownloader(this)
        appUpdater = AppUpdater(this)

        val serviceIntent = Intent(this, CaptureService::class.java)
        bindService(serviceIntent, connection, Context.BIND_AUTO_CREATE)

        setContent {
            DriftRootScreen()
        }
    }

    @Composable
    private fun DriftRootScreen() {
        val uiScope = rememberCoroutineScope()
        var activeTab by remember { mutableIntStateOf(0) }
        var searchQuery by remember { mutableStateOf("") }
        var selectedRecording by remember { mutableStateOf<RecordingEntity?>(null) }

        var modelsReady by remember { mutableStateOf(modelDownloader.areModelsReady()) }
        var isDownloadingModels by remember { mutableStateOf(false) }
        var modelStatusText by remember { mutableStateOf<String?>(null) }
        var modelProgress by remember { mutableFloatStateOf(0f) }

        var availableUpdate by remember { mutableStateOf<ReleaseInfo?>(null) }
        var isUpdating by remember { mutableStateOf(false) }

        val capture by serviceState.collectAsState()
        val playback by player.state.collectAsState()

        LaunchedEffect(Unit) {
            availableUpdate = appUpdater.checkForUpdate()
        }

        val recordings by remember(searchQuery) {
            if (searchQuery.isBlank()) db.dao().observeRecordings()
            else db.dao().searchRecordings(searchQuery)
        }.collectAsState(initial = emptyList())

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
                if (activeTab == 0) {
                    CaptureScreen(
                        state = capture,
                        modelsReady = modelsReady,
                        isDownloadingModels = isDownloadingModels,
                        modelStatusText = modelStatusText,
                        modelProgress = modelProgress,
                        onSelectLanguage = { code ->
                            captureService?.setTargetLanguage(code)
                        },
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
                        onToggleRecord = {
                            if (capture.isRecording) {
                                captureService?.stopCapture()
                            } else {
                                requestPermissionsAndRecord()
                            }
                        }
                    )
                } else {
                    LibraryScreen(
                        recordings = recordings,
                        selectedRecording = selectedRecording,
                        segments = segments,
                        playback = playback,
                        searchQuery = searchQuery,
                        onSearchChange = { searchQuery = it },
                        onSelectRecording = { rec ->
                            selectedRecording = rec
                            player.loadAndPlay(rec.id, rec.durationMs, startMs = 0L)
                        },
                        onDeleteRecording = { rec ->
                            if (selectedRecording?.id == rec.id) {
                                player.stop()
                                selectedRecording = null
                            }
                            lifecycleScope.launch {
                                db.dao().deleteRecording(rec.id)
                                cryptoStore.deleteRecording(rec.id)
                            }
                        },
                        onTogglePlay = { player.togglePlayPause() },
                        onSeek = { ms -> player.seekTo(ms) }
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
                    label = "LIBRARY",
                    selected = activeTab == 1,
                    modifier = Modifier.weight(1f),
                    onClick = { activeTab = 1 }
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
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                letterSpacing = 1.4.sp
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
        player.release()
        runCatching { unbindService(connection) }
        super.onDestroy()
    }
}
