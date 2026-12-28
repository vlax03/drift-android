package com.drift.recorder

import android.Manifest
import android.accounts.AccountManager
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import com.drift.recorder.ai.LocalMeetingSummarizer
import com.drift.recorder.ai.ModelDownloader
import com.drift.recorder.audio.AudioCuePlayer
import com.drift.recorder.audio.CaptureService
import com.drift.recorder.audio.CaptureState
import com.drift.recorder.audio.EncryptedPcmPlayer
import com.drift.recorder.data.DeviceConditionChecker
import com.drift.recorder.data.DeviceConditions
import com.drift.recorder.data.DriftDatabase
import com.drift.recorder.data.DriftSettings
import com.drift.recorder.data.DriftSettingsStore
import com.drift.recorder.data.InputValidator
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.data.SyncStatus
import com.drift.recorder.security.CryptoAudioStore
import com.drift.recorder.sync.AiHandoffContext
import com.drift.recorder.sync.AiHandoffGuideGenerator
import com.drift.recorder.sync.CloudSyncWorker
import com.drift.recorder.sync.DriveMasterFileIds
import com.drift.recorder.sync.GoogleDriveApiClient
import com.drift.recorder.sync.GoogleDriveExporter
import com.drift.recorder.sync.GoogleDriveSyncWorker
import com.drift.recorder.sync.LaptopBridgeServer
import com.drift.recorder.sync.TranscriptExporter
import com.drift.recorder.sync.awaitTask
import com.drift.recorder.ui.CaptureScreen
import com.drift.recorder.ui.DriftColors
import com.drift.recorder.ui.GoogleDriveFolderPickerDialog
import com.drift.recorder.ui.LibraryScreen
import com.drift.recorder.ui.SettingsScreen
import com.drift.recorder.update.AppUpdater
import com.drift.recorder.update.ReleaseInfo
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class PendingTranscribePrompt(
    val recordingId: String?,
    val title: String,
    val conditions: DeviceConditions
)

private enum class PendingDriveAction {
    PICK_FOLDER,
    SYNC_NOW
}

private data class DrivePickerSession(
    val accountEmail: String,
    val accessToken: String
)

class MainActivity : ComponentActivity() {

    private var captureService: CaptureService? = null
    private var isServiceBound = false
    private var stateCollectJob: Job? = null
    private var pendingStartCapture = false
    private val serviceState = MutableStateFlow(CaptureState())
    private val autoExportStatusFlow = MutableStateFlow<String?>(null)

    private val driveSyncBusyFlow = MutableStateFlow(false)
    private val driveStatusFlow = MutableStateFlow<String?>(null)
    private val driveNeedsOAuthSetupHintFlow = MutableStateFlow(false)
    private val drivePickerSessionFlow = MutableStateFlow<DrivePickerSession?>(null)
    private var pendingDriveEmail: String? = null
    private var pendingDriveAction: PendingDriveAction = PendingDriveAction.PICK_FOLDER
    private var driveAuthLaunchElapsedMs: Long = 0L

    private lateinit var db: DriftDatabase
    private lateinit var settingsStore: DriftSettingsStore
    private lateinit var cryptoStore: CryptoAudioStore
    private lateinit var player: EncryptedPcmPlayer
    private lateinit var modelDownloader: ModelDownloader
    private lateinit var appUpdater: AppUpdater
    private lateinit var laptopBridge: LaptopBridgeServer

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

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        val label = GoogleDriveExporter.readableFolderName(uri)
        settingsStore.update {
            it.copy(
                autoExportFolderUri = uri.toString(),
                autoExportFolderLabel = label
            )
        }
        autoExportStatusFlow.value = "Syncing to $label..."
        lifecycleScope.launch {
            val res = GoogleDriveExporter.syncToAutoExportFolder(this@MainActivity, uri.toString())
            autoExportStatusFlow.value = if (res.ok) "✓ ${res.message}" else "✗ ${res.message}"
        }
    }

    private val googleAccountPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) {
            driveSyncBusyFlow.value = false
            return@registerForActivityResult
        }
        val pickedEmail = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)?.trim()
        if (pickedEmail.isNullOrBlank()) {
            driveSyncBusyFlow.value = false
            driveStatusFlow.value = "No Google account selected"
            return@registerForActivityResult
        }
        authorizeGoogleDrive(pickedEmail, PendingDriveAction.PICK_FOLDER)
    }

    private val googleDriveAuthLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val elapsedMs = if (driveAuthLaunchElapsedMs > 0L) {
            SystemClock.elapsedRealtime() - driveAuthLaunchElapsedMs
        } else {
            null
        }
        driveAuthLaunchElapsedMs = 0L

        val data = result.data
        if (data == null) {
            driveSyncBusyFlow.value = false
            if (result.resultCode != Activity.RESULT_OK) {
                val info = GoogleDriveApiClient.classifyCancelledResolutionWithoutData(elapsedMs)
                Log.w(
                    "DriftDriveAuth",
                    "Drive auth resolution returned resultCode=${result.resultCode} with null data (elapsedMs=$elapsedMs)"
                )
                driveNeedsOAuthSetupHintFlow.value = info.needsOAuthSetupHint
                driveStatusFlow.value = info.userMessage
            } else {
                driveStatusFlow.value = "Google Drive returned an empty authorization result"
            }
            return@registerForActivityResult
        }

        // Always inspect the returned Intent via Play Services even when resultCode != RESULT_OK:
        // Play Services embeds the real Status (e.g. 8 UNREGISTERED_ON_API_CONSOLE,
        // 10 DEVELOPER_ERROR, or 16 Account reauth failed) inside RESULT_CANCELED intents.
        runCatching {
            val authResult = Identity.getAuthorizationClient(this)
                .getAuthorizationResultFromIntent(data)
            if (!GoogleDriveApiClient.hasRequiredDriveScope(authResult.grantedScopes)) {
                driveSyncBusyFlow.value = false
                driveStatusFlow.value = "Google Drive file access checkbox was not selected — please retry and allow Drive access."
                return@registerForActivityResult
            }
            val token = authResult.accessToken
            if (token.isNullOrBlank()) {
                driveSyncBusyFlow.value = false
                driveStatusFlow.value = "Google Drive did not return an access token"
            } else {
                val email = pendingDriveEmail?.takeIf { it.isNotBlank() }
                    ?: authResult.toGoogleSignInAccount()?.email
                onDriveAuthorized(token, email, pendingDriveAction)
            }
        }.onFailure { err ->
            handleDriveAuthError(err, elapsedMs)
        }
    }

    private fun launchGoogleAccountPicker() {
        driveStatusFlow.value = null
        driveNeedsOAuthSetupHintFlow.value = false
        runCatching {
            val intent = AccountManager.newChooseAccountIntent(
                null,
                null,
                arrayOf("com.google"),
                null,
                null,
                null,
                null
            )
            googleAccountPickerLauncher.launch(intent)
        }.onFailure {
            // Fallback directly to Play Services account/consent sheet if OS picker unavailable
            authorizeGoogleDrive(null, PendingDriveAction.PICK_FOLDER)
        }
    }

    private fun authorizeGoogleDrive(email: String?, action: PendingDriveAction) {
        pendingDriveEmail = email
        pendingDriveAction = action
        driveSyncBusyFlow.value = true
        driveNeedsOAuthSetupHintFlow.value = false
        driveStatusFlow.value = if (action == PendingDriveAction.SYNC_NOW) {
            "Connecting to Google Drive..."
        } else {
            "Authorizing ${email ?: "Google account"}..."
        }

        lifecycleScope.launch {
            runCatching {
                val request = GoogleDriveApiClient.buildAuthRequest(email)
                val authResult = Identity.getAuthorizationClient(this@MainActivity)
                    .authorize(request)
                    .awaitTask()
                if (authResult.hasResolution() && authResult.pendingIntent != null) {
                    val req = IntentSenderRequest.Builder(authResult.pendingIntent!!.intentSender).build()
                    driveAuthLaunchElapsedMs = SystemClock.elapsedRealtime()
                    googleDriveAuthLauncher.launch(req)
                } else if (!GoogleDriveApiClient.hasRequiredDriveScope(authResult.grantedScopes)) {
                    driveSyncBusyFlow.value = false
                    driveStatusFlow.value = "Google Drive file access permission was not granted — please retry."
                } else {
                    val token = authResult.accessToken
                    if (token.isNullOrBlank()) {
                        driveSyncBusyFlow.value = false
                        driveStatusFlow.value = "Could not obtain Google Drive access token"
                    } else {
                        val resolvedKnownEmail = email?.takeIf { it.isNotBlank() }
                            ?: authResult.toGoogleSignInAccount()?.email
                        onDriveAuthorized(token, resolvedKnownEmail, action)
                    }
                }
            }.onFailure { err ->
                handleDriveAuthError(err, elapsedMs = null)
            }
        }
    }

    private fun onDriveAuthorized(
        accessToken: String,
        knownEmail: String?,
        action: PendingDriveAction
    ) {
        lifecycleScope.launch {
            runCatching {
                val resolvedEmail = knownEmail?.takeIf { it.isNotBlank() }
                    ?: GoogleDriveApiClient.fetchAccountInfo(accessToken).email.ifBlank { "Google Account" }
                val previousEmail = settingsStore.current.driveAccountEmail
                val switchedAccount = previousEmail.isNotBlank() &&
                    !previousEmail.equals(resolvedEmail, ignoreCase = true)

                settingsStore.update {
                    it.copy(
                        driveAccountEmail = resolvedEmail,
                        driveFolderId = if (switchedAccount) "" else it.driveFolderId,
                        driveFolderPath = if (switchedAccount) "" else it.driveFolderPath,
                        driveMeetingsFileId = if (switchedAccount) "" else it.driveMeetingsFileId,
                        driveActionsFileId = if (switchedAccount) "" else it.driveActionsFileId,
                        driveReportFileId = if (switchedAccount) "" else it.driveReportFileId,
                        driveGuideFileId = if (switchedAccount) "" else it.driveGuideFileId
                    )
                }

                when (action) {
                    PendingDriveAction.PICK_FOLDER -> {
                        driveSyncBusyFlow.value = false
                        driveStatusFlow.value = "Choose a Google Drive folder for your notes"
                        drivePickerSessionFlow.value = DrivePickerSession(
                            accountEmail = resolvedEmail,
                            accessToken = accessToken
                        )
                    }

                    PendingDriveAction.SYNC_NOW -> {
                        val current = settingsStore.current
                        if (current.driveFolderId.isBlank()) {
                            driveSyncBusyFlow.value = false
                            drivePickerSessionFlow.value = DrivePickerSession(
                                accountEmail = resolvedEmail,
                                accessToken = accessToken
                            )
                        } else {
                            syncToDriveWithToken(
                                accessToken = accessToken,
                                folderId = current.driveFolderId,
                                folderPath = current.driveFolderPath
                            )
                        }
                    }
                }
            }.onFailure { err ->
                handleDriveAuthError(err)
            }
        }
    }

    private fun syncToDriveWithToken(
        accessToken: String,
        folderId: String,
        folderPath: String
    ) {
        driveSyncBusyFlow.value = true
        driveStatusFlow.value = "Syncing notes & AI Setup Guide to ${folderPath.ifBlank { GoogleDriveApiClient.ROOT_FOLDER_NAME }}..."
        lifecycleScope.launch {
            val accountEmail = settingsStore.current.driveAccountEmail
            val report = GoogleDriveApiClient.syncAllToDriveFolder(
                context = this@MainActivity,
                accessToken = accessToken,
                folderId = folderId,
                folderPath = folderPath,
                accountEmail = accountEmail
            )
            if (report.ok) {
                settingsStore.update { cur ->
                    if (cur.driveFolderId == folderId) {
                        cur.copy(
                            driveMeetingsFileId = report.masterFileIds.meetingsCsvId,
                            driveActionsFileId = report.masterFileIds.actionItemsCsvId,
                            driveReportFileId = report.masterFileIds.fieldReportTxtId,
                            driveGuideFileId = report.masterFileIds.guideFileId
                        )
                    } else {
                        cur
                    }
                }
            }
            driveSyncBusyFlow.value = false
            driveStatusFlow.value = if (report.ok) "✓ ${report.message}" else "✗ ${report.message}"
        }
    }

    private fun openAiGuideInDrive() {
        val current = settingsStore.current
        if (!current.isDriveLocationReady) return
        val url = AiHandoffGuideGenerator.buildFileUrl(current.driveGuideFileId)
            ?: AiHandoffGuideGenerator.buildFolderUrl(current.driveFolderId)
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            driveStatusFlow.value = "Could not open Google Drive link on this device"
        }
    }

    private fun copyAiGuideToClipboard(onCopied: () -> Unit) {
        val current = settingsStore.current
        if (!current.isDriveLocationReady) return
        lifecycleScope.launch(Dispatchers.IO) {
            val dao = db.dao()
            val recs = dao.getAllRecordingsOnce()
            val sumsById = dao.getAllSummariesOnce().associateBy { it.recordingId }
            val actsByRec = dao.getAllActionItemsOnce().groupBy { it.recordingId }
            val segsByRec = recs.associate { it.id to dao.getSegmentsOnce(it.id) }
            val guideText = AiHandoffGuideGenerator.generate(
                AiHandoffContext(
                    accountEmail = current.driveAccountEmail,
                    folderId = current.driveFolderId,
                    folderPath = current.driveFolderPath,
                    masterFileIds = DriveMasterFileIds(
                        meetingsCsvId = current.driveMeetingsFileId,
                        actionItemsCsvId = current.driveActionsFileId,
                        fieldReportTxtId = current.driveReportFileId,
                        guideFileId = current.driveGuideFileId
                    ),
                    recordings = recs,
                    summariesById = sumsById,
                    actionsByRecordingId = actsByRec,
                    segmentsByRecordingId = segsByRec
                )
            )
            withContext(Dispatchers.Main) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Drift AI Setup Guide", guideText))
                onCopied()
            }
        }
    }

    private fun handleDriveAuthError(err: Throwable, elapsedMs: Long? = null) {
        driveSyncBusyFlow.value = false
        val apiEx = err as? ApiException
        val code = apiEx?.statusCode
        val rawMsg = err.message.orEmpty()
        Log.w("DriftDriveAuth", "Drive authorization failed (code=$code, elapsedMs=$elapsedMs): $rawMsg", err)

        val info = GoogleDriveApiClient.classifyAuthError(
            statusCode = code,
            rawMessage = rawMsg,
            elapsedMs = elapsedMs
        )
        driveNeedsOAuthSetupHintFlow.value = info.needsOAuthSetupHint
        driveStatusFlow.value = info.userMessage
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PENDING_DRIVE_EMAIL, pendingDriveEmail)
        outState.putString(STATE_PENDING_DRIVE_ACTION, pendingDriveAction.name)
        outState.putLong(STATE_DRIVE_AUTH_LAUNCH_MS, driveAuthLaunchElapsedMs)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        if (savedInstanceState != null) {
            pendingDriveEmail = savedInstanceState.getString(STATE_PENDING_DRIVE_EMAIL)
            pendingDriveAction = savedInstanceState.getString(STATE_PENDING_DRIVE_ACTION)
                ?.let { runCatching { PendingDriveAction.valueOf(it) }.getOrNull() }
                ?: PendingDriveAction.PICK_FOLDER
            driveAuthLaunchElapsedMs = savedInstanceState.getLong(STATE_DRIVE_AUTH_LAUNCH_MS, 0L)
        }

        db = DriftDatabase.get(this)
        settingsStore = DriftSettingsStore.get(this)
        cryptoStore = CryptoAudioStore.get(this)
        player = EncryptedPcmPlayer(this, cryptoStore)
        modelDownloader = ModelDownloader(this)
        appUpdater = AppUpdater(this)
        laptopBridge = LaptopBridgeServer(this)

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
        var expandedRecordingId by remember { mutableStateOf<String?>(null) }

        var modelsReady by remember { mutableStateOf(modelDownloader.areModelsReady()) }
        var isDownloadingModels by remember { mutableStateOf(false) }
        var modelStatusText by remember { mutableStateOf<String?>(null) }
        var modelProgress by remember { mutableFloatStateOf(0f) }

        var heavyModelReady by remember { mutableStateOf(modelDownloader.isHeavyModelReady()) }
        var isDownloadingHeavy by remember { mutableStateOf(false) }
        var heavyProgress by remember { mutableFloatStateOf(0f) }
        var heavyStatusText by remember { mutableStateOf<String?>(null) }

        var availableUpdate by remember { mutableStateOf<ReleaseInfo?>(null) }
        var isUpdating by remember { mutableStateOf(false) }

        var transcribePrompt by remember { mutableStateOf<PendingTranscribePrompt?>(null) }

        val capture by serviceState.collectAsState()
        val playback by player.state.collectAsState()
        val settings by settingsStore.settings.collectAsState()
        val laptopBridgeState by laptopBridge.state.collectAsState()
        val autoExportStatus by autoExportStatusFlow.collectAsState()
        val driveSyncBusy by driveSyncBusyFlow.collectAsState()
        val driveStatusMessage by driveStatusFlow.collectAsState()
        val driveNeedsOAuthSetupHint by driveNeedsOAuthSetupHintFlow.collectAsState()
        val drivePickerSession by drivePickerSessionFlow.collectAsState()

        val pendingChargeCount by db.dao().observePendingCount().collectAsState(initial = 0)
        val pendingSyncCount by db.dao().observePendingSyncCount().collectAsState(initial = 0)
        val totalBytesFreed by db.dao().observeTotalBytesFreed().collectAsState(initial = 0L)
        val recordingSpeakers by db.dao().observeRecordingSpeakers().collectAsState(initial = emptyList())

        fun prepareStandardModels() {
            if (isDownloadingModels || modelsReady) return
            isDownloadingModels = true
            modelStatusText = if (modelDownloader.hasBundledStandardModels()) {
                "Preparing built-in Standard model..."
            } else {
                "Downloading Standard model..."
            }
            uiScope.launch {
                runCatching {
                    modelDownloader.ensureStandardModelsReady { done, total, frac, name ->
                        modelProgress = ((done + frac) / total.toFloat()).coerceIn(0f, 1f)
                        modelStatusText = if (modelDownloader.hasBundledStandardModels()) {
                            "Preparing $name ($done/$total)"
                        } else {
                            "Fetching $name ($done/$total)"
                        }
                    }
                    modelsReady = modelDownloader.areModelsReady()
                    modelStatusText = null
                }.onFailure { err ->
                    modelStatusText = "Setup failed: ${err.message}"
                }
                isDownloadingModels = false
            }
        }

        LaunchedEffect(Unit) {
            if (!modelsReady) {
                prepareStandardModels()
            }
            availableUpdate = appUpdater.checkForUpdate()
        }

        val recordings by remember(searchQuery) {
            if (searchQuery.isBlank()) db.dao().observeRecordings()
            else db.dao().searchRecordings(searchQuery)
        }.collectAsState(initial = emptyList())

        val expandedRecording: RecordingEntity? = remember(recordings, expandedRecordingId) {
            recordings.firstOrNull { it.id == expandedRecordingId }
        }

        LaunchedEffect(expandedRecording?.id, expandedRecording?.audioDeleted) {
            if (expandedRecording?.audioDeleted == true && playback.activeRecordingId == expandedRecording.id) {
                player.stop()
            }
        }

        val expandedSegments by remember(expandedRecording?.id) {
            expandedRecording?.let { db.dao().observeSegments(it.id) } ?: flowOf(emptyList())
        }.collectAsState(initial = emptyList())

        val expandedSummary by remember(expandedRecording?.id) {
            expandedRecording?.let { db.dao().observeSummary(it.id) } ?: flowOf(null)
        }.collectAsState(initial = null)

        val expandedActionItems by remember(expandedRecording?.id) {
            expandedRecording?.let { db.dao().observeActionItems(it.id) } ?: flowOf(emptyList())
        }.collectAsState(initial = emptyList())

        fun markPendingSyncIfEnabled(recordingId: String) {
            lifecycleScope.launch(Dispatchers.IO) {
                db.dao().updateSyncStatus(recordingId, SyncStatus.PENDING_SYNC, null)
                val current = settingsStore.current
                if (current.driveAutoSyncEnabled && current.isDriveLocationReady) {
                    GoogleDriveSyncWorker.schedule(this@MainActivity, current)
                }
                if (current.cloudSyncEnabled && CloudSyncWorker.isValidWebhookUrl(current.cloudSyncWebhookUrl)) {
                    CloudSyncWorker.schedule(this@MainActivity, current)
                }
                if (current.autoExportFolderUri.isNotBlank()) {
                    GoogleDriveExporter.syncToAutoExportFolder(this@MainActivity, current.autoExportFolderUri)
                }
            }
        }

        fun summarizeRecordingLocally(rec: RecordingEntity) {
            lifecycleScope.launch(Dispatchers.IO) {
                val segs = db.dao().getSegmentsOnce(rec.id)
                if (segs.isEmpty()) return@launch
                val res = LocalMeetingSummarizer.summarize(rec, segs)
                db.dao().upsertSummary(res.summary)
                db.dao().deleteActionItemsForRecording(rec.id)
                if (res.actionItems.isNotEmpty()) {
                    db.dao().insertActionItems(res.actionItems)
                }
                db.dao().updateSyncStatus(rec.id, SyncStatus.PENDING_SYNC, null)
                val current = settingsStore.current
                if (current.driveAutoSyncEnabled && current.isDriveLocationReady) {
                    GoogleDriveSyncWorker.schedule(this@MainActivity, current)
                }
                if (current.cloudSyncEnabled && CloudSyncWorker.isValidWebhookUrl(current.cloudSyncWebhookUrl)) {
                    CloudSyncWorker.schedule(this@MainActivity, current)
                }
                if (current.autoExportFolderUri.isNotBlank()) {
                    GoogleDriveExporter.syncToAutoExportFolder(this@MainActivity, current.autoExportFolderUri)
                }
            }
        }

        fun applySettingsUpdate(transform: (DriftSettings) -> DriftSettings) {
            settingsStore.update(transform)
            val updated = settingsStore.current
            CloudSyncWorker.schedule(this@MainActivity, updated)
            if (updated.driveAutoSyncEnabled && updated.isDriveLocationReady) {
                GoogleDriveSyncWorker.schedule(this@MainActivity, updated)
            }
            if (updated.autoTranscribeAfterCapture && pendingChargeCount > 0) {
                ChargingTranscriptionWorker.scheduleQueue(this@MainActivity, updated, replaceExisting = true)
            }
        }

        fun requestTranscription(recordingId: String?, title: String) {
            if (!modelDownloader.areModelsReady()) {
                activeTab = 0
                modelStatusText = "Download offline models first (~740 MB)."
                return
            }
            val cond = DeviceConditionChecker.check(this@MainActivity)
            val current = settingsStore.current
            val needsPowerChoice = !cond.isCharging && current.transcribeOnlyWhenCharging
            val needsWifiChoice = !cond.isOnWifi && current.transcribeOnlyOnWifi

            if (needsPowerChoice || needsWifiChoice) {
                transcribePrompt = PendingTranscribePrompt(
                    recordingId = recordingId,
                    title = title,
                    conditions = cond
                )
            } else {
                if (recordingId != null) {
                    ChargingTranscriptionWorker.runNowForRecording(this@MainActivity, recordingId)
                } else {
                    ChargingTranscriptionWorker.runNow(this@MainActivity)
                }
            }
        }

        drivePickerSession?.let { session ->
            GoogleDriveFolderPickerDialog(
                accountEmail = session.accountEmail,
                accessToken = session.accessToken,
                onDismiss = {
                    drivePickerSessionFlow.value = null
                    if (settings.driveFolderId.isBlank()) {
                        driveStatusFlow.value = "Account connected — tap Choose to pick a Drive folder"
                    }
                },
                onFolderSelected = { folderId, folderPath ->
                    drivePickerSessionFlow.value = null
                    val changedFolder = settingsStore.current.driveFolderId != folderId
                    settingsStore.update {
                        it.copy(
                            driveFolderId = folderId,
                            driveFolderPath = folderPath,
                            driveMeetingsFileId = if (changedFolder) "" else it.driveMeetingsFileId,
                            driveActionsFileId = if (changedFolder) "" else it.driveActionsFileId,
                            driveReportFileId = if (changedFolder) "" else it.driveReportFileId,
                            driveGuideFileId = if (changedFolder) "" else it.driveGuideFileId
                        )
                    }
                    syncToDriveWithToken(
                        accessToken = session.accessToken,
                        folderId = folderId,
                        folderPath = folderPath
                    )
                }
            )
        }

        transcribePrompt?.let { prompt ->
            TranscribeRequirementsDialog(
                prompt = prompt,
                settings = settings,
                onUpdateSettings = ::applySettingsUpdate,
                onDismiss = { transcribePrompt = null },
                onConfirmStart = {
                    val recId = prompt.recordingId
                    transcribePrompt = null
                    if (recId != null) {
                        ChargingTranscriptionWorker.runNowForRecording(this@MainActivity, recId)
                    } else {
                        ChargingTranscriptionWorker.runNow(this@MainActivity)
                    }
                }
            )
        }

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
                        isPreparingModels = isDownloadingModels,
                        modelStatusText = modelStatusText,
                        modelProgress = modelProgress,
                        useHeavyAsrModel = settings.useHeavyAsrModel,
                        heavyModelReady = heavyModelReady,
                        lowRamForHeavy = remember { !modelDownloader.hasRecommendedRamForHeavyModel(this@MainActivity) },
                        isDownloadingHeavy = isDownloadingHeavy,
                        heavyProgress = heavyProgress,
                        heavyStatusText = heavyStatusText,
                        onPrepareStandardModels = ::prepareStandardModels,
                        onSelectHeavyModel = { heavy ->
                            applySettingsUpdate { it.copy(useHeavyAsrModel = heavy) }
                        },
                        onDownloadHeavyModel = {
                            isDownloadingHeavy = true
                            heavyStatusText = "Starting heavy model download..."
                            uiScope.launch {
                                runCatching {
                                    modelDownloader.downloadHeavyModel { done, total, frac, name ->
                                        heavyProgress = ((done + frac) / total.toFloat()).coerceIn(0f, 1f)
                                        heavyStatusText = "Fetching $name ($done/$total)"
                                    }
                                    heavyModelReady = modelDownloader.isHeavyModelReady()
                                    heavyStatusText = null
                                }.onFailure { err ->
                                    heavyStatusText = "Failed: ${err.message}"
                                }
                                isDownloadingHeavy = false
                            }
                        },
                        onRemoveHeavyModel = {
                            modelDownloader.deleteHeavyModel()
                            heavyModelReady = false
                            applySettingsUpdate { it.copy(useHeavyAsrModel = false) }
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
                        recordingSpeakers = recordingSpeakers,
                        expandedRecordingId = expandedRecordingId,
                        expandedSegments = expandedSegments,
                        expandedSummary = expandedSummary,
                        expandedActionItems = expandedActionItems,
                        playback = playback,
                        searchQuery = searchQuery,
                        onSearchChange = { searchQuery = it },
                        onToggleExpandRecording = { rec ->
                            if (expandedRecordingId == rec.id) {
                                // Second tap collapses and stops playback
                                expandedRecordingId = null
                                if (playback.activeRecordingId == rec.id) {
                                    player.stop()
                                }
                            } else {
                                expandedRecordingId = rec.id
                                if (playback.activeRecordingId != null && playback.activeRecordingId != rec.id) {
                                    player.stop()
                                }
                            }
                        },
                        onCollapseExpanded = {
                            if (expandedRecordingId != null) {
                                if (playback.activeRecordingId == expandedRecordingId) {
                                    player.stop()
                                }
                                expandedRecordingId = null
                            }
                        },
                        onDeleteRecording = { rec ->
                            if (expandedRecordingId == rec.id) {
                                player.stop()
                                expandedRecordingId = null
                            }
                            lifecycleScope.launch {
                                db.dao().deleteRecording(rec.id)
                                cryptoStore.deleteRecording(rec.id)
                            }
                        },
                        onDeleteAudioOnly = { rec ->
                            if (playback.activeRecordingId == rec.id) {
                                player.stop()
                            }
                            lifecycleScope.launch {
                                val freed = cryptoStore.deleteRecording(rec.id)
                                db.dao().markAudioDeletedManually(rec.id, freed)
                            }
                        },
                        onTogglePlay = { rec ->
                            if (playback.activeRecordingId == rec.id && playback.errorMessage == null) {
                                player.togglePlayPause()
                            } else if (!rec.audioDeleted && cryptoStore.hasAudioFile(rec.id)) {
                                player.loadAndPlay(
                                    rec.id,
                                    rec.speechDurationMs.takeIf { it > 0L } ?: rec.durationMs,
                                    startMs = 0L
                                )
                            }
                        },
                        onSeek = { rec, ms ->
                            if (playback.activeRecordingId == rec.id && playback.errorMessage == null) {
                                player.seekTo(ms)
                            } else if (!rec.audioDeleted && cryptoStore.hasAudioFile(rec.id)) {
                                player.loadAndPlay(
                                    rec.id,
                                    rec.speechDurationMs.takeIf { it > 0L } ?: rec.durationMs,
                                    startMs = ms
                                )
                            }
                        },
                        onTranscribeRecording = { rec ->
                            requestTranscription(rec.id, rec.title)
                        },
                        onSummarizeRecording = { rec ->
                            summarizeRecordingLocally(rec)
                        },
                        onToggleActionItem = { recId, itemId, completed ->
                            lifecycleScope.launch(Dispatchers.IO) {
                                db.dao().setActionItemCompleted(itemId, completed)
                                markPendingSyncIfEnabled(recId)
                            }
                        },
                        onRenameSpeaker = { recId, oldLabel, newLabel ->
                            val cleanSpeaker = InputValidator.sanitizeSpeakerName(newLabel, oldLabel)
                            if (cleanSpeaker != oldLabel) {
                                lifecycleScope.launch(Dispatchers.IO) {
                                    db.dao().renameSpeaker(recId, oldLabel, cleanSpeaker)
                                    db.dao().renameActionItemOwner(recId, oldLabel, cleanSpeaker)
                                    // Refresh local summary if one already exists so real names appear everywhere
                                    val rec = db.dao().getRecordingById(recId)
                                    val existingSummary = db.dao().getSummaryOnce(recId)
                                    if (rec != null && existingSummary != null) {
                                        val segs = db.dao().getSegmentsOnce(recId)
                                        if (segs.isNotEmpty()) {
                                            val updatedSum = LocalMeetingSummarizer.summarize(rec, segs)
                                            db.dao().upsertSummary(updatedSum.summary)
                                        }
                                    }
                                    markPendingSyncIfEnabled(recId)
                                }
                            }
                        },
                        onUpdateTitleAndTag = { recId, title, tagLabel, tagColorHex ->
                            val cleanTitle = InputValidator.sanitizeTitle(title, "Untitled")
                            val cleanTag = InputValidator.sanitizeTag(tagLabel)
                            val cleanColor = if (cleanTag != null) {
                                InputValidator.normalizeTagColorHex(tagColorHex)
                            } else null
                            lifecycleScope.launch(Dispatchers.IO) {
                                db.dao().renameRecording(recId, cleanTitle)
                                db.dao().updateTag(recId, cleanTag, cleanColor)
                                markPendingSyncIfEnabled(recId)
                            }
                        },
                        onShareCsv = { rec, segs, sum, acts ->
                            TranscriptExporter.shareCsvFile(this@MainActivity, rec, segs, sum, acts)
                        },
                        onShareAiPromptPack = { rec, segs, sum, acts ->
                            TranscriptExporter.shareAiPromptPack(this@MainActivity, rec, segs, sum, acts)
                        },
                        onEmailMeeting = { rec, segs, sum, acts ->
                            TranscriptExporter.emailSingleMeeting(this@MainActivity, rec, segs, sum, acts)
                        },
                        onExportFilteredBatchCsv = { filteredRecs ->
                            lifecycleScope.launch(Dispatchers.IO) {
                                val summariesById = db.dao().getAllSummariesOnce().associateBy { it.recordingId }
                                val actionsByRec = db.dao().getAllActionItemsOnce().groupBy { it.recordingId }
                                val csv = TranscriptExporter.formatMeetingsSummaryCsv(
                                    recordings = filteredRecs,
                                    summariesById = summariesById,
                                    actionsByRecordingId = actionsByRec
                                )
                                withContext(Dispatchers.Main) {
                                    TranscriptExporter.shareCsvContent(
                                        context = this@MainActivity,
                                        fileBaseName = "drift_meetings_summary",
                                        subject = "Drift Meetings Summary (${filteredRecs.size})",
                                        csvContent = csv,
                                        chooserTitle = "Export Filtered Meetings CSV"
                                    )
                                }
                            }
                        },
                        onEmailFilteredBatch = { filteredRecs ->
                            lifecycleScope.launch(Dispatchers.IO) {
                                val summariesById = db.dao().getAllSummariesOnce().associateBy { it.recordingId }
                                val actionsByRec = db.dao().getAllActionItemsOnce().groupBy { it.recordingId }
                                val segmentsByRec = filteredRecs.associate { it.id to db.dao().getSegmentsOnce(it.id) }
                                withContext(Dispatchers.Main) {
                                    TranscriptExporter.emailFilteredBatch(
                                        context = this@MainActivity,
                                        recordings = filteredRecs,
                                        summariesById = summariesById,
                                        actionsByRecordingId = actionsByRec,
                                        segmentsByRecordingId = segmentsByRec
                                    )
                                }
                            }
                        }
                    )

                    else -> SettingsScreen(
                        settings = settings,
                        pendingChargeCount = pendingChargeCount,
                        pendingSyncCount = pendingSyncCount,
                        totalBytesFreed = totalBytesFreed,
                        laptopBridge = laptopBridgeState,
                        driveSyncBusy = driveSyncBusy,
                        driveStatusMessage = driveStatusMessage,
                        driveNeedsOAuthSetupHint = driveNeedsOAuthSetupHint,
                        autoExportStatus = autoExportStatus,
                        onUpdateSettings = ::applySettingsUpdate,
                        onTranscribeNow = {
                            requestTranscription(null, "$pendingChargeCount pending recordings")
                        },
                        onSyncNow = {
                            CloudSyncWorker.syncNow(this@MainActivity, settingsStore.current)
                        },
                        onConnectGoogleDrive = {
                            launchGoogleAccountPicker()
                        },
                        onChooseDriveFolder = {
                            val email = settingsStore.current.driveAccountEmail.takeIf { it.isNotBlank() }
                            if (email == null) {
                                launchGoogleAccountPicker()
                            } else {
                                authorizeGoogleDrive(email, PendingDriveAction.PICK_FOLDER)
                            }
                        },
                        onSyncGoogleDriveNow = {
                            val current = settingsStore.current
                            if (current.driveAccountEmail.isBlank()) {
                                launchGoogleAccountPicker()
                            } else {
                                authorizeGoogleDrive(current.driveAccountEmail, PendingDriveAction.SYNC_NOW)
                            }
                        },
                        onOpenAiGuideInDrive = ::openAiGuideInDrive,
                        onCopyAiGuide = ::copyAiGuideToClipboard,
                        onDisconnectGoogleDrive = {
                            settingsStore.update {
                                it.copy(
                                    driveAccountEmail = "",
                                    driveFolderId = "",
                                    driveFolderPath = "",
                                    driveMeetingsFileId = "",
                                    driveActionsFileId = "",
                                    driveReportFileId = "",
                                    driveGuideFileId = ""
                                )
                            }
                            driveStatusFlow.value = "Disconnected from Google Drive"
                            driveNeedsOAuthSetupHintFlow.value = false
                        },
                        onSaveMeetingsToDrive = {
                            uiScope.launch {
                                GoogleDriveExporter.saveMeetingsCsvToDrive(this@MainActivity)
                            }
                        },
                        onSaveActionItemsToDrive = {
                            uiScope.launch {
                                GoogleDriveExporter.saveActionItemsCsvToDrive(this@MainActivity)
                            }
                        },
                        onSaveReportToDrive = {
                            uiScope.launch {
                                GoogleDriveExporter.saveStructuredReportToDrive(this@MainActivity)
                            }
                        },
                        onPickAutoExportFolder = {
                            folderPickerLauncher.launch(null)
                        },
                        onSyncAutoExportFolderNow = {
                            val uri = settingsStore.current.autoExportFolderUri
                            if (uri.isNotBlank()) {
                                autoExportStatusFlow.value = "Syncing..."
                                uiScope.launch {
                                    val res = GoogleDriveExporter.syncToAutoExportFolder(this@MainActivity, uri)
                                    autoExportStatusFlow.value = if (res.ok) "✓ ${res.message}" else "✗ ${res.message}"
                                }
                            }
                        },
                        onClearAutoExportFolder = {
                            applySettingsUpdate {
                                it.copy(autoExportFolderUri = "", autoExportFolderLabel = "")
                            }
                            autoExportStatusFlow.value = null
                        },
                        onTestDingDong = {
                            uiScope.launch {
                                AudioCuePlayer.playDing()
                                delay(350L)
                                AudioCuePlayer.playDong()
                            }
                        },
                        onToggleLaptopBridge = { enable ->
                            if (enable) laptopBridge.start() else laptopBridge.stop()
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
                    label = "LIBRARY",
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
    private fun TranscribeRequirementsDialog(
        prompt: PendingTranscribePrompt,
        settings: DriftSettings,
        onUpdateSettings: ((DriftSettings) -> DriftSettings) -> Unit,
        onDismiss: () -> Unit,
        onConfirmStart: () -> Unit
    ) {
        val cond = prompt.conditions
        val powerAllowed = cond.isCharging || !settings.transcribeOnlyWhenCharging
        val wifiAllowed = cond.isOnWifi || !settings.transcribeOnlyOnWifi
        val readyToStart = powerAllowed && wifiAllowed

        AlertDialog(
            onDismissRequest = onDismiss,
            containerColor = DriftColors.CanvasWhite,
            title = {
                Text(
                    text = "Allow settings to transcribe",
                    color = DriftColors.InkBlack,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "${prompt.title}\n${if (cond.isCharging) "Plugged in" else "On battery"} · ${if (cond.isOnWifi) "Wi-Fi" else "Cellular / Offline"}",
                        color = DriftColors.BlueInk,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )

                    if (!cond.isCharging) {
                        RequirementToggleRow(
                            title = "Allow transcription on battery",
                            allowed = !settings.transcribeOnlyWhenCharging,
                            onAllowedChange = { allow ->
                                onUpdateSettings { it.copy(transcribeOnlyWhenCharging = !allow) }
                            }
                        )
                    }

                    if (!cond.isOnWifi) {
                        RequirementToggleRow(
                            title = "Allow transcription on cellular / offline",
                            allowed = !settings.transcribeOnlyOnWifi,
                            onAllowedChange = { allow ->
                                onUpdateSettings { it.copy(transcribeOnlyOnWifi = !allow) }
                            }
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = readyToStart,
                    onClick = onConfirmStart
                ) {
                    Text(
                        text = if (readyToStart) "START" else "ALLOW SETTINGS",
                        color = if (readyToStart) DriftColors.BlueInk else DriftColors.InkBlack.copy(alpha = 0.35f),
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text("CANCEL", color = DriftColors.InkBlack)
                }
            }
        )
    }

    @Composable
    private fun RequirementToggleRow(
        title: String,
        allowed: Boolean,
        onAllowedChange: (Boolean) -> Unit
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                color = DriftColors.InkBlack,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp)
            )
            Switch(
                checked = allowed,
                onCheckedChange = onAllowedChange,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = DriftColors.CanvasWhite,
                    checkedTrackColor = DriftColors.InkBlack,
                    uncheckedThumbColor = DriftColors.InkBlack,
                    uncheckedTrackColor = DriftColors.IceWash
                )
            )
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
        laptopBridge.stop()
        player.release()
        if (isServiceBound) {
            isServiceBound = false
            runCatching { unbindService(connection) }
        }
        super.onDestroy()
    }

    companion object {
        private const val STATE_PENDING_DRIVE_EMAIL = "pending_drive_email"
        private const val STATE_PENDING_DRIVE_ACTION = "pending_drive_action"
        private const val STATE_DRIVE_AUTH_LAUNCH_MS = "drive_auth_launch_ms"
    }
}
