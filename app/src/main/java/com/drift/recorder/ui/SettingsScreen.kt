package com.drift.recorder.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drift.recorder.BuildConfig
import com.drift.recorder.data.DriftSettings
import com.drift.recorder.data.InputValidator
import com.drift.recorder.sync.CloudSyncWorker
import com.drift.recorder.sync.GoogleDriveApiClient
import com.drift.recorder.sync.GoogleWorkspaceSetup
import com.drift.recorder.sync.LaptopBridgeState
import com.drift.recorder.sync.TranscriptExporter
import com.drift.recorder.sync.WebhookTestResult
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(
    settings: DriftSettings,
    pendingChargeCount: Int,
    pendingSyncCount: Int,
    totalBytesFreed: Long,
    laptopBridge: LaptopBridgeState,
    driveSyncBusy: Boolean,
    driveStatusMessage: String?,
    driveNeedsOAuthSetupHint: Boolean,
    autoExportStatus: String?,
    onUpdateSettings: ((DriftSettings) -> DriftSettings) -> Unit,
    onTranscribeNow: () -> Unit,
    onSyncNow: () -> Unit,
    onConnectGoogleDrive: () -> Unit,
    onChooseDriveFolder: () -> Unit,
    onSyncGoogleDriveNow: () -> Unit,
    onDisconnectGoogleDrive: () -> Unit,
    onSaveMeetingsToDrive: () -> Unit,
    onSaveActionItemsToDrive: () -> Unit,
    onSaveReportToDrive: () -> Unit,
    onPickAutoExportFolder: () -> Unit,
    onSyncAutoExportFolderNow: () -> Unit,
    onClearAutoExportFolder: () -> Unit,
    onTestDingDong: () -> Unit,
    onToggleLaptopBridge: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var openHelpKey by remember { mutableStateOf<String?>(null) }
    var copiedScriptBanner by remember { mutableStateOf(false) }
    var copiedSha1Banner by remember { mutableStateOf(false) }
    var isTestingWebhook by remember { mutableStateOf(false) }
    var webhookTestResult by remember { mutableStateOf<WebhookTestResult?>(null) }
    var showQuickShareTools by remember { mutableStateOf(false) }
    var showAdvancedSheetsSync by remember {
        mutableStateOf(settings.cloudSyncEnabled || settings.cloudSyncWebhookUrl.isNotBlank())
    }
    val appSha1 = remember { GoogleDriveApiClient.getAppSigningSha1(context) }

    fun toggleHelp(key: String) {
        openHelpKey = if (openHelpKey == key) null else key
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DriftColors.CanvasWhite)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "SETTINGS",
            color = DriftColors.InkBlack,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.6.sp,
            modifier = Modifier.padding(bottom = 6.dp)
        )

        MinimalSectionLabel("TRANSCRIPTION & LOCAL SUMMARY")

        HelpToggleRow(
            helpKey = "auto_transcribe",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Auto-transcribe after recording",
            helpText = "Starts local transcription automatically the moment you stop and save a recording — works on battery, cellular data, or offline.",
            checked = settings.autoTranscribeAfterCapture,
            onCheckedChange = { v -> onUpdateSettings { it.copy(autoTranscribeAfterCapture = v) } }
        )

        HelpToggleRow(
            helpKey = "auto_summarize",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Auto-summarize locally on phone",
            helpText = "Runs Drift's 100% offline on-device summarizer right after transcription to extract what was discussed, decisions, action items by party, and deadlines.",
            checked = settings.autoSummarizeAfterTranscript,
            onCheckedChange = { v -> onUpdateSettings { it.copy(autoSummarizeAfterTranscript = v) } }
        )

        HelpToggleRow(
            helpKey = "charge_only",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Wait for charger to transcribe",
            helpText = "OFF (default) transcribes on battery right away. Turn ON to save battery in the field and wait until plugged in.",
            checked = settings.transcribeOnlyWhenCharging,
            onCheckedChange = { v -> onUpdateSettings { it.copy(transcribeOnlyWhenCharging = v) } }
        )

        HelpToggleRow(
            helpKey = "wifi_transcribe",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Wait for Wi-Fi to transcribe",
            helpText = "OFF (default) allows transcription on cellular data or completely offline. Turn ON to wait for Wi-Fi before starting background jobs.",
            checked = settings.transcribeOnlyOnWifi,
            onCheckedChange = { v -> onUpdateSettings { it.copy(transcribeOnlyOnWifi = v) } }
        )

        HelpToggleRow(
            helpKey = "trim_silence",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Trim silence",
            helpText = "OFF (default) records 100% unmodified raw audio without cutting pauses. Turn ON to skip dead air while keeping a 0.25s pre-roll before speech starts.",
            checked = settings.trimSilenceDuringCapture,
            onCheckedChange = { v -> onUpdateSettings { it.copy(trimSilenceDuringCapture = v) } }
        )

        HelpToggleRow(
            helpKey = "auto_delete",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Auto-delete audio after verify",
            helpText = "OFF (default) keeps audio files until you manually tap Drop Audio in Library. Turn ON to automatically remove audio once a transcript passes validation.",
            checked = settings.autoDeleteAudioAfterValidation,
            onCheckedChange = { v -> onUpdateSettings { it.copy(autoDeleteAudioAfterValidation = v) } }
        )

        if (pendingChargeCount > 0) {
            OutlinedButton(
                onClick = onTranscribeNow,
                border = BorderStroke(1.dp, DriftColors.InkBlack),
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp)
            ) {
                Text(
                    text = "TRANSCRIBE $pendingChargeCount PENDING",
                    color = DriftColors.InkBlack,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.sp
                )
            }
        }

        HorizontalDivider(color = DriftColors.Hairline, thickness = 1.dp, modifier = Modifier.padding(vertical = 6.dp))
        MinimalSectionLabel("SPEAKERS & AUDIO")

        HelpToggleRow(
            helpKey = "speaker_id",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Identify speakers",
            helpText = "Separates voices into Speaker 1, Speaker 2, etc. Tap any speaker name in Library to rename them (e.g. Speaker 1 -> Alex) and automatically update action item owners.",
            checked = settings.speakerIdEnabled,
            onCheckedChange = { v -> onUpdateSettings { it.copy(speakerIdEnabled = v) } }
        )

        HelpToggleRow(
            helpKey = "overlap_iso",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Isolate overlapping voices",
            helpText = "When two people talk at the same time, isolates each speaker's voice separately before transcribing so cross-talk stays accurate.",
            checked = settings.isolateOverlappingSpeech,
            onCheckedChange = { v -> onUpdateSettings { it.copy(isolateOverlappingSpeech = v) } }
        )

        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = "Expected speakers",
                        color = DriftColors.InkBlack,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.width(6.dp))
                    HelpBubble(
                        active = openHelpKey == "expected_speakers",
                        onClick = { toggleHelp("expected_speakers") }
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(-1 to "AUTO", 2 to "2", 3 to "3", 4 to "4").forEach { (value, label) ->
                        val selected = settings.expectedSpeakers == value
                        Surface(
                            color = if (selected) DriftColors.InkBlack else DriftColors.IceWash,
                            shape = CircleShape,
                            modifier = Modifier.clickable {
                                onUpdateSettings { it.copy(expectedSpeakers = value) }
                            }
                        ) {
                            Text(
                                text = label,
                                color = if (selected) DriftColors.CanvasWhite else DriftColors.BlueInk,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp)
                            )
                        }
                    }
                }
            }
            AnimatedVisibility(visible = openHelpKey == "expected_speakers") {
                HelpCallout(
                    "Set to 2 for a 1-on-1 conversation so two voices never split into extra speakers. Use AUTO when group size varies."
                )
            }
        }

        HelpToggleRow(
            helpKey = "ding_dong",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Headphone Ding / Dong cues",
            helpText = "One press on your Bluetooth or wired headset button pauses (Dong) or resumes (Ding) capture without touching your phone.",
            checked = settings.audioCuesEnabled,
            onCheckedChange = { v -> onUpdateSettings { it.copy(audioCuesEnabled = v) } }
        )

        if (settings.audioCuesEnabled) {
            OutlinedButton(
                onClick = onTestDingDong,
                border = BorderStroke(1.dp, DriftColors.Hairline),
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "TEST DING / DONG",
                    color = DriftColors.InkBlack,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 1.sp
                )
            }
        }

        HorizontalDivider(color = DriftColors.Hairline, thickness = 1.dp, modifier = Modifier.padding(vertical = 6.dp))
        MinimalSectionLabel("LAPTOP ACCESS (FREE)")

        HelpToggleRow(
            helpKey = "laptop_bridge",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Open on laptop (Wi-Fi Bridge)",
            helpText = "Serves a temporary PIN-protected dashboard straight from your phone over local Wi-Fi. Open the URL in your laptop browser to filter meetings, view all action items & deadlines, download CSV/Markdown, or copy AI prompt packs — $0 and zero software to install.",
            checked = laptopBridge.isRunning,
            onCheckedChange = onToggleLaptopBridge
        )

        AnimatedVisibility(visible = laptopBridge.isRunning || !laptopBridge.error.isNullOrBlank()) {
            Surface(
                color = DriftColors.IceWash.copy(alpha = 0.7f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (!laptopBridge.error.isNullOrBlank()) {
                        Text(
                            text = laptopBridge.error,
                            color = DriftColors.BlueInk,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    } else if (!laptopBridge.url.isNullOrBlank() && !laptopBridge.pin.isNullOrBlank()) {
                        Text(
                            text = "Open in your laptop browser (same Wi-Fi):",
                            color = DriftColors.InkBlack.copy(alpha = 0.7f),
                            fontSize = 11.sp
                        )
                        Text(
                            text = laptopBridge.url,
                            color = DriftColors.InkBlack,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "PIN: ${laptopBridge.pin}",
                                color = DriftColors.BlueInk,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 2.sp
                            )
                            Text(
                                text = "SHARE LINK",
                                color = DriftColors.InkBlack,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.8.sp,
                                modifier = Modifier.clickable {
                                    TranscriptExporter.sharePlainText(
                                        context = context,
                                        subject = "Drift Laptop Bridge",
                                        body = "Drift Laptop Bridge\nURL: ${laptopBridge.url}\nPIN: ${laptopBridge.pin}",
                                        chooserTitle = "Send link to laptop"
                                    )
                                }
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider(color = DriftColors.Hairline, thickness = 1.dp, modifier = Modifier.padding(vertical = 6.dp))
        MinimalSectionLabel("GOOGLE DRIVE SYNC ($0)")

        // Primary card: Connect Google Drive -> Pick Account -> Pick Project/Folder Location -> Auto-Sync
        Surface(
            color = DriftColors.IceWash.copy(alpha = 0.55f),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (!settings.isDriveConnected) {
                    Text(
                        text = "DIRECT GOOGLE DRIVE SYNC",
                        color = DriftColors.BlueInk,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp
                    )
                    Text(
                        text = "Connect your Google account and pick a Drive folder (project location). Drift automatically syncs your Meetings CSV, Action Items CSV, and structured .txt reports straight into that folder.",
                        color = DriftColors.InkBlack.copy(alpha = 0.8f),
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                    Button(
                        onClick = onConnectGoogleDrive,
                        enabled = !driveSyncBusy,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = DriftColors.InkBlack,
                            contentColor = DriftColors.CanvasWhite
                        ),
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                    ) {
                        Text(
                            text = if (driveSyncBusy) "CONNECTING..." else "CONNECT GOOGLE DRIVE",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.9.sp
                        )
                    }
                } else {
                    // Connected account header
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "GOOGLE ACCOUNT",
                                color = DriftColors.BlueInk,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.9.sp
                            )
                            Text(
                                text = settings.driveAccountEmail,
                                color = DriftColors.InkBlack,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                text = "SWITCH",
                                color = DriftColors.BlueInk,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.6.sp,
                                modifier = Modifier.clickable(enabled = !driveSyncBusy) {
                                    onConnectGoogleDrive()
                                }
                            )
                            Text(
                                text = "DISCONNECT",
                                color = DriftColors.InkBlack.copy(alpha = 0.55f),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.6.sp,
                                modifier = Modifier.clickable(enabled = !driveSyncBusy) {
                                    onDisconnectGoogleDrive()
                                }
                            )
                        }
                    }

                    HorizontalDivider(color = DriftColors.Hairline, thickness = 0.7.dp)

                    // Project / Folder Location row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = "DRIVE LOCATION (PROJECT FOLDER)",
                                color = DriftColors.BlueInk,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.9.sp
                            )
                            Text(
                                text = if (settings.driveFolderId.isNotBlank()) {
                                    settings.driveFolderPath.ifBlank { GoogleDriveApiClient.ROOT_FOLDER_NAME }
                                } else {
                                    "Not selected — tap Choose Location"
                                },
                                color = if (settings.driveFolderId.isNotBlank()) {
                                    DriftColors.InkBlack
                                } else {
                                    DriftColors.InkBlack.copy(alpha = 0.55f)
                                },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        OutlinedButton(
                            onClick = onChooseDriveFolder,
                            enabled = !driveSyncBusy,
                            border = BorderStroke(1.dp, DriftColors.InkBlack),
                            shape = RoundedCornerShape(18.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            modifier = Modifier.height(34.dp)
                        ) {
                            Text(
                                text = if (settings.driveFolderId.isNotBlank()) "CHANGE" else "CHOOSE",
                                color = DriftColors.InkBlack,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.6.sp
                            )
                        }
                    }

                    HelpToggleRow(
                        helpKey = "drive_auto_sync",
                        openHelpKey = openHelpKey,
                        onToggleHelp = ::toggleHelp,
                        title = "Auto-sync after recording",
                        helpText = "Automatically uploads updated Drift_Meetings.csv, Drift_Action_Items.csv, and per-meeting .txt / .csv reports into your chosen Drive location.",
                        checked = settings.driveAutoSyncEnabled,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(driveAutoSyncEnabled = v) } }
                    )

                    HelpToggleRow(
                        helpKey = "drive_wifi_only",
                        openHelpKey = openHelpKey,
                        onToggleHelp = ::toggleHelp,
                        title = "Drive sync on Wi-Fi only",
                        helpText = "OFF (default) syncs over cellular or Wi-Fi right away in the field. Turn ON to wait for Wi-Fi.",
                        checked = settings.driveSyncWifiOnly,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(driveSyncWifiOnly = v) } }
                    )

                    Button(
                        onClick = {
                            if (settings.driveFolderId.isBlank()) onChooseDriveFolder()
                            else onSyncGoogleDriveNow()
                        },
                        enabled = !driveSyncBusy,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = DriftColors.InkBlack,
                            contentColor = DriftColors.CanvasWhite
                        ),
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(42.dp)
                    ) {
                        Text(
                            text = when {
                                driveSyncBusy -> "SYNCING TO DRIVE..."
                                settings.driveFolderId.isBlank() -> "CHOOSE DRIVE LOCATION"
                                else -> "SYNC TO DRIVE NOW"
                            },
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.9.sp
                        )
                    }
                }

                driveStatusMessage?.let { msg ->
                    Text(
                        text = msg,
                        color = if (msg.startsWith("✓")) DriftColors.BlueInk else DriftColors.InkBlack,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                var showOAuthSetupCard by remember(driveNeedsOAuthSetupHint) {
                    mutableStateOf(driveNeedsOAuthSetupHint)
                }

                if (!settings.isDriveConnected || driveNeedsOAuthSetupHint) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showOAuthSetupCard = !showOAuthSetupCard }
                            .padding(vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "OAuth setup & APK SHA-1 fingerprint",
                            color = DriftColors.InkBlack.copy(alpha = 0.65f),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = if (showOAuthSetupCard) "HIDE" else "SHOW",
                            color = DriftColors.BlueInk,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.6.sp
                        )
                    }
                }

                // Publisher/developer OAuth registration details (auto-expanded on OAuth config/reauth error)
                AnimatedVisibility(visible = showOAuthSetupCard) {
                    Surface(
                        color = DriftColors.CanvasWhite,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, DriftColors.BlueInk.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "APP PUBLISHER GOOGLE OAUTH SETUP ($0)",
                                color = DriftColors.BlueInk,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.8.sp
                            )
                            Text(
                                text = "Set up once in console.cloud.google.com (no billing; works for all public users):\n" +
                                    "1. APIs & Services → Library → Enable Google Drive API.\n" +
                                    "2. Google Auth Platform → Audience → External → Publish App (or add your email under Test users).\n" +
                                    "3. Google Auth Platform → Data Access → Add non-sensitive scope drive.file.\n" +
                                    "4. Google Auth Platform → Clients → Create Client → Android with package & SHA-1 below (wait 2–5 min):",
                                color = DriftColors.InkBlack.copy(alpha = 0.82f),
                                fontSize = 11.sp,
                                lineHeight = 16.sp
                            )
                            Text(
                                text = "Package: ${context.packageName}\nScope:   ${GoogleDriveApiClient.DRIVE_SCOPE}\nSHA-1:   $appSha1",
                                color = DriftColors.InkBlack,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                lineHeight = 15.sp
                            )
                            OutlinedButton(
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("Drift APK SHA-1", appSha1))
                                    copiedSha1Banner = true
                                },
                                border = BorderStroke(1.dp, DriftColors.BlueInk),
                                shape = RoundedCornerShape(18.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(34.dp)
                            ) {
                                Text(
                                    text = if (copiedSha1Banner) "SHA-1 COPIED ✓" else "COPY SHA-1 FINGERPRINT",
                                    color = DriftColors.BlueInk,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 0.7.sp
                                )
                            }
                        }
                    }
                }
            }
        }

        // Collapsible manual quick-save / local folder export options
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { showQuickShareTools = !showQuickShareTools }
                .padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Manual upload & local sync folder",
                color = DriftColors.InkBlack.copy(alpha = 0.72f),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = if (showQuickShareTools) "HIDE" else "SHOW",
                color = DriftColors.BlueInk,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.7.sp
            )
        }

        AnimatedVisibility(visible = showQuickShareTools) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(
                    color = DriftColors.CanvasWhite,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, DriftColors.Hairline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "1-TAP UPLOAD TO GOOGLE DRIVE APP",
                            color = DriftColors.BlueInk,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = onSaveMeetingsToDrive,
                                border = BorderStroke(1.dp, DriftColors.InkBlack),
                                shape = RoundedCornerShape(20.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(36.dp)
                            ) {
                                Text(
                                    text = "MEETINGS CSV",
                                    color = DriftColors.InkBlack,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            OutlinedButton(
                                onClick = onSaveActionItemsToDrive,
                                border = BorderStroke(1.dp, DriftColors.InkBlack),
                                shape = RoundedCornerShape(20.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(36.dp)
                            ) {
                                Text(
                                    text = "TASKS CSV",
                                    color = DriftColors.InkBlack,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = onSaveReportToDrive,
                            border = BorderStroke(1.dp, DriftColors.BlueInk),
                            shape = RoundedCornerShape(20.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(34.dp)
                        ) {
                            Text(
                                text = "UPLOAD FULL REPORT (.TXT)",
                                color = DriftColors.BlueInk,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                Surface(
                    color = DriftColors.CanvasWhite,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, DriftColors.Hairline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "LOCAL AUTO-EXPORT FOLDER",
                            color = DriftColors.BlueInk,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp
                        )
                        if (settings.autoExportFolderUri.isBlank()) {
                            OutlinedButton(
                                onClick = onPickAutoExportFolder,
                                border = BorderStroke(1.dp, DriftColors.InkBlack),
                                shape = RoundedCornerShape(20.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(36.dp)
                            ) {
                                Text(
                                    text = "CHOOSE PHONE FOLDER",
                                    color = DriftColors.InkBlack,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        } else {
                            Text(
                                text = "Folder: ${settings.autoExportFolderLabel.ifBlank { "Selected" }}",
                                color = DriftColors.InkBlack,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = onSyncAutoExportFolderNow,
                                    border = BorderStroke(1.dp, DriftColors.InkBlack),
                                    shape = RoundedCornerShape(20.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                    modifier = Modifier
                                        .weight(1.2f)
                                        .height(34.dp)
                                ) {
                                    Text("SYNC NOW", color = DriftColors.InkBlack, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                }
                                OutlinedButton(
                                    onClick = onPickAutoExportFolder,
                                    border = BorderStroke(1.dp, DriftColors.Hairline),
                                    shape = RoundedCornerShape(20.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(34.dp)
                                ) {
                                    Text("CHANGE", color = DriftColors.InkBlack, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                                }
                                OutlinedButton(
                                    onClick = onClearAutoExportFolder,
                                    border = BorderStroke(1.dp, DriftColors.Hairline),
                                    shape = RoundedCornerShape(20.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                    modifier = Modifier
                                        .weight(0.9f)
                                        .height(34.dp)
                                ) {
                                    Text("CLEAR", color = DriftColors.InkBlack.copy(alpha = 0.65f), fontSize = 10.sp)
                                }
                            }
                        }
                        autoExportStatus?.let { status ->
                            Text(
                                text = status,
                                color = if (status.startsWith("✓")) DriftColors.BlueInk else DriftColors.InkBlack.copy(alpha = 0.7f),
                                fontSize = 11.sp
                            )
                        }
                    }
                }
            }
        }

        // Collapsible Advanced: Live Background Google Sheets Sync (Apps Script)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { showAdvancedSheetsSync = !showAdvancedSheetsSync }
                .padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Advanced: Live background Sheets sync",
                color = DriftColors.InkBlack.copy(alpha = 0.72f),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = if (showAdvancedSheetsSync) "HIDE" else "SETUP",
                color = DriftColors.BlueInk,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.7.sp
            )
        }

        AnimatedVisibility(visible = showAdvancedSheetsSync) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HelpToggleRow(
                    helpKey = "sheets_sync",
                    openHelpKey = openHelpKey,
                    onToggleHelp = ::toggleHelp,
                    title = "Enable Apps Script live sync",
                    helpText = "Optional hands-free webhook that appends rows to a Google Sheet & creates Google Docs automatically in the background.",
                    checked = settings.cloudSyncEnabled,
                    onCheckedChange = { v -> onUpdateSettings { it.copy(cloudSyncEnabled = v) } }
                )

                AnimatedVisibility(visible = settings.cloudSyncEnabled) {
                    val webhookErr = InputValidator.validateWebhookError(settings.cloudSyncWebhookUrl)
                    val webhookValid = InputValidator.isValidHttpsWebhookUrl(settings.cloudSyncWebhookUrl)

                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Surface(
                            color = DriftColors.IceWash.copy(alpha = 0.55f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "APPS SCRIPT SETUP (OPTIONAL)",
                                    color = DriftColors.BlueInk,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 1.sp
                                )
                                Text(
                                    text = "1. On your laptop open sheets.new → Extensions → Apps Script.\n" +
                                        "2. Paste the Drift script → Deploy → New deployment → Web app (Execute as: Me, Access: Anyone).\n" +
                                        "3. Paste the Web App URL below and tap TEST.",
                                    color = DriftColors.InkBlack.copy(alpha = 0.8f),
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            val script = GoogleWorkspaceSetup.buildAppsScript(settings.cloudSyncSecret)
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                            cm.setPrimaryClip(ClipData.newPlainText("Drift Google Apps Script", script))
                                            copiedScriptBanner = true
                                        },
                                        border = BorderStroke(1.dp, DriftColors.InkBlack),
                                        shape = RoundedCornerShape(20.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(34.dp)
                                    ) {
                                        Text(
                                            text = if (copiedScriptBanner) "SCRIPT COPIED ✓" else "COPY SCRIPT",
                                            color = DriftColors.InkBlack,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            letterSpacing = 0.7.sp
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            val script = GoogleWorkspaceSetup.buildAppsScript(settings.cloudSyncSecret)
                                            TranscriptExporter.sharePlainText(
                                                context = context,
                                                subject = "Drift Google Workspace Hub Script",
                                                body = "Paste into sheets.new -> Extensions -> Apps Script -> Deploy as Web App:\n\n$script",
                                                chooserTitle = "Send setup script to laptop"
                                            )
                                        },
                                        border = BorderStroke(1.dp, DriftColors.BlueInk),
                                        shape = RoundedCornerShape(20.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(34.dp)
                                    ) {
                                        Text(
                                            text = "SEND TO LAPTOP",
                                            color = DriftColors.BlueInk,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            letterSpacing = 0.7.sp
                                        )
                                    }
                                }
                            }
                        }

                        HelpToggleRow(
                            helpKey = "sync_power",
                            openHelpKey = openHelpKey,
                            onToggleHelp = ::toggleHelp,
                            title = "Require power to sync",
                            helpText = "OFF (default) syncs on battery whenever network rules are met. Turn ON to wait until plugged in.",
                            checked = settings.syncRequireCharging,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(syncRequireCharging = v) } }
                        )

                        HelpToggleRow(
                            helpKey = "sync_wifi",
                            openHelpKey = openHelpKey,
                            onToggleHelp = ::toggleHelp,
                            title = "Sync on Wi-Fi only",
                            helpText = "ON (default) waits for Wi-Fi before uploading to Google Workspace. Turn OFF to also sync on cellular data.",
                            checked = settings.syncWifiOnly,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(syncWifiOnly = v) } }
                        )

                        OutlinedTextField(
                            value = settings.cloudSyncWebhookUrl,
                            onValueChange = { url ->
                                webhookTestResult = null
                                onUpdateSettings { it.copy(cloudSyncWebhookUrl = url.trim()) }
                            },
                            label = { Text("Google Web App URL", fontSize = 12.sp) },
                            placeholder = { Text("https://script.google.com/macros/s/.../exec", fontSize = 12.sp) },
                            singleLine = true,
                            isError = webhookErr != null,
                            supportingText = webhookErr?.let { err -> { Text(err, fontSize = 11.sp) } },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = DriftColors.InkBlack,
                                unfocusedBorderColor = DriftColors.Hairline
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )

                        OutlinedTextField(
                            value = settings.cloudSyncSecret,
                            onValueChange = { sec ->
                                copiedScriptBanner = false
                                webhookTestResult = null
                                onUpdateSettings { it.copy(cloudSyncSecret = sec.trim()) }
                            },
                            label = { Text("Secret (optional, auto-embedded in script)", fontSize = 12.sp) },
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = DriftColors.InkBlack,
                                unfocusedBorderColor = DriftColors.Hairline
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )

                        if (settings.cloudSyncWebhookUrl.isNotBlank()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        if (isTestingWebhook) return@OutlinedButton
                                        isTestingWebhook = true
                                        webhookTestResult = null
                                        scope.launch {
                                            webhookTestResult = CloudSyncWorker.testConnection(
                                                settings.cloudSyncWebhookUrl,
                                                settings.cloudSyncSecret
                                            )
                                            isTestingWebhook = false
                                        }
                                    },
                                    enabled = webhookValid && !isTestingWebhook,
                                    border = BorderStroke(
                                        1.dp,
                                        if (webhookValid) DriftColors.BlueInk else DriftColors.Hairline
                                    ),
                                    shape = RoundedCornerShape(24.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp)
                                ) {
                                    Text(
                                        text = if (isTestingWebhook) "TESTING..." else "TEST",
                                        color = if (webhookValid) DriftColors.BlueInk else DriftColors.InkBlack.copy(alpha = 0.35f),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        letterSpacing = 0.9.sp
                                    )
                                }

                                Button(
                                    onClick = onSyncNow,
                                    enabled = webhookValid,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = DriftColors.InkBlack,
                                        contentColor = DriftColors.CanvasWhite
                                    ),
                                    shape = RoundedCornerShape(24.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                    modifier = Modifier
                                        .weight(1.4f)
                                        .height(38.dp)
                                ) {
                                    Text(
                                        text = if (pendingSyncCount > 0) "SYNC $pendingSyncCount NOW" else "SYNC NOW",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        letterSpacing = 0.9.sp
                                    )
                                }
                            }
                        }

                        webhookTestResult?.let { res ->
                            Surface(
                                color = if (res.ok) DriftColors.IceWash else DriftColors.Hairline.copy(alpha = 0.6f),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = if (res.ok) "✓ ${res.message}" else "✗ ${res.message}",
                                    color = if (res.ok) DriftColors.BlueInk else DriftColors.InkBlack,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        HorizontalDivider(color = DriftColors.Hairline, thickness = 1.dp)
        Text(
            text = "Drift v${BuildConfig.VERSION_NAME} · Pending: $pendingChargeCount · Freed: ${formatFreed(totalBytesFreed)}",
            color = DriftColors.InkBlack.copy(alpha = 0.45f),
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            modifier = Modifier.padding(top = 6.dp, bottom = 12.dp)
        )
    }
}

@Composable
private fun MinimalSectionLabel(title: String) {
    Text(
        text = title,
        color = DriftColors.BlueInk,
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.2.sp,
        modifier = Modifier.padding(top = 2.dp, bottom = 2.dp)
    )
}

@Composable
private fun HelpBubble(
    active: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(19.dp)
            .background(
                color = if (active) DriftColors.BlueInk else DriftColors.IceWash,
                shape = CircleShape
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = "?",
            color = if (active) DriftColors.CanvasWhite else DriftColors.BlueInk,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun HelpCallout(text: String) {
    Surface(
        color = DriftColors.IceWash.copy(alpha = 0.7f),
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 2.dp, bottom = 6.dp)
    ) {
        Text(
            text = text,
            color = DriftColors.InkBlack.copy(alpha = 0.8f),
            fontSize = 12.sp,
            lineHeight = 17.sp,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
        )
    }
}

@Composable
private fun HelpToggleRow(
    helpKey: String,
    openHelpKey: String?,
    onToggleHelp: (String) -> Unit,
    title: String,
    helpText: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val showHelp = openHelpKey == helpKey
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 10.dp)
            ) {
                Text(
                    text = title,
                    color = DriftColors.InkBlack,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
                Spacer(Modifier.width(6.dp))
                HelpBubble(
                    active = showHelp,
                    onClick = { onToggleHelp(helpKey) }
                )
            }
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = DriftColors.CanvasWhite,
                    checkedTrackColor = DriftColors.InkBlack,
                    uncheckedThumbColor = DriftColors.InkBlack,
                    uncheckedTrackColor = DriftColors.IceWash
                )
            )
        }
        AnimatedVisibility(visible = showHelp) {
            HelpCallout(helpText)
        }
    }
}

private fun formatFreed(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    if (bytes < 1024L * 1024L) return "${bytes / 1024L} KB"
    return "%.1f MB".format(bytes / (1024.0 * 1024.0))
}
