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
import com.drift.recorder.sync.AiHandoffGuideGenerator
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
    summaryModelReady: Boolean,
    lowRamForSummaryModel: Boolean,
    isModelTransferBusy: Boolean,
    isAiStageRunning: Boolean,
    modelErrorMessage: String?,
    onUpdateSettings: ((DriftSettings) -> DriftSettings) -> Unit,
    onDownloadSummaryModel: () -> Unit,
    onRemoveSummaryModel: () -> Unit,
    onTranscribeNow: () -> Unit,
    onSyncNow: () -> Unit,
    onConnectGoogleDrive: () -> Unit,
    onChooseDriveFolder: () -> Unit,
    onSyncGoogleDriveNow: () -> Unit,
    onOpenAiGuideInDrive: () -> Unit,
    onCopyAiGuide: (onCopied: () -> Unit) -> Unit,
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
    var copiedGuideBanner by remember(settings.driveFolderId, settings.driveGuideFileId) {
        mutableStateOf(false)
    }
    var copiedScriptBanner by remember { mutableStateOf(false) }
    var copiedSha1Banner by remember { mutableStateOf(false) }
    var isTestingWebhook by remember { mutableStateOf(false) }
    var webhookTestResult by remember { mutableStateOf<WebhookTestResult?>(null) }
    var showMoreOptions by remember {
        mutableStateOf(settings.cloudSyncEnabled || settings.cloudSyncWebhookUrl.isNotBlank())
    }
    var showCustomSheetsSetup by remember {
        mutableStateOf(settings.cloudSyncEnabled || settings.cloudSyncWebhookUrl.isNotBlank())
    }
    var showDeveloperSetupInfo by remember { mutableStateOf(false) }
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

        // =========================================================================
        // 1. GOOGLE DRIVE & AI (Hero setup at the top)
        // =========================================================================
        MinimalSectionLabel("GOOGLE DRIVE & AI")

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
                        text = "AUTO-BACKUP & AI HANDOFF",
                        color = DriftColors.BlueInk,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp
                    )
                    Text(
                        text = "Back up your notes to Google Drive automatically. Drift also saves an AI Setup Guide in your folder so ChatGPT, Claude, or Gemini can read your notes right away.",
                        color = DriftColors.InkBlack.copy(alpha = 0.82f),
                        fontSize = 12.sp,
                        lineHeight = 18.sp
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
                    // Connected Google account header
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

                    // Save Folder row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = "SAVE FOLDER",
                                color = DriftColors.BlueInk,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.9.sp
                            )
                            Text(
                                text = if (settings.driveFolderId.isNotBlank()) {
                                    settings.driveFolderPath.ifBlank { GoogleDriveApiClient.ROOT_FOLDER_NAME }
                                } else {
                                    "Not chosen yet — tap Choose"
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
                        title = "Sync automatically after recording",
                        helpText = "Saves your updated meeting notes, to-do lists, transcripts, and AI Setup Guide to Google Drive right after each recording is turned into text.",
                        checked = settings.driveAutoSyncEnabled,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(driveAutoSyncEnabled = v) } }
                    )

                    HelpToggleRow(
                        helpKey = "drive_wifi_only",
                        openHelpKey = openHelpKey,
                        onToggleHelp = ::toggleHelp,
                        title = "Only sync on Wi-Fi",
                        helpText = "Leave OFF to sync right away on cellular or Wi-Fi. Turn ON if you want Drift to wait for Wi-Fi before uploading.",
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
                                settings.driveFolderId.isBlank() -> "CHOOSE DRIVE FOLDER"
                                else -> "SYNC TO DRIVE NOW"
                            },
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.9.sp
                        )
                    }

                    // AI Setup Guide quick actions (zero local files stored)
                    if (settings.isDriveLocationReady) {
                        Surface(
                            color = DriftColors.CanvasWhite,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, DriftColors.Hairline),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(11.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = "AI SETUP GUIDE",
                                        color = DriftColors.BlueInk,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 0.9.sp
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    HelpBubble(
                                        active = openHelpKey == "ai_setup_guide",
                                        onClick = { toggleHelp("ai_setup_guide") }
                                    )
                                }
                                Text(
                                    text = "Saved as ${AiHandoffGuideGenerator.FILE_NAME} in your Drive folder. Give it to ChatGPT, Claude, or Gemini so it knows how to read your notes.",
                                    color = DriftColors.InkBlack.copy(alpha = 0.78f),
                                    fontSize = 11.sp,
                                    lineHeight = 16.sp
                                )
                                AnimatedVisibility(visible = openHelpKey == "ai_setup_guide") {
                                    HelpCallout(
                                        "Every time Drift syncs to Google Drive, it refreshes this instruction file inside your Drive folder (nothing extra is saved on your phone). Open it in Drive or copy the text to paste straight into an AI chat."
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = onOpenAiGuideInDrive,
                                        enabled = !driveSyncBusy,
                                        border = BorderStroke(1.dp, DriftColors.InkBlack),
                                        shape = RoundedCornerShape(18.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(34.dp)
                                    ) {
                                        Text(
                                            text = "OPEN IN DRIVE",
                                            color = DriftColors.InkBlack,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            letterSpacing = 0.6.sp
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            onCopyAiGuide { copiedGuideBanner = true }
                                        },
                                        enabled = !driveSyncBusy,
                                        border = BorderStroke(1.dp, DriftColors.BlueInk),
                                        shape = RoundedCornerShape(18.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(34.dp)
                                    ) {
                                        Text(
                                            text = if (copiedGuideBanner) "COPIED ✓" else "COPY TEXT",
                                            color = DriftColors.BlueInk,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            letterSpacing = 0.6.sp
                                        )
                                    }
                                }
                            }
                        }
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

                // Auto-expand developer OAuth diagnostics only if an actual OAuth setup error occurred
                AnimatedVisibility(visible = driveNeedsOAuthSetupHint) {
                    OAuthDeveloperSetupCard(
                        packageName = context.packageName,
                        appSha1 = appSha1,
                        copiedSha1Banner = copiedSha1Banner,
                        onCopySha1 = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("Drift APK SHA-1", appSha1))
                            copiedSha1Banner = true
                        }
                    )
                }
            }
        }

        // =========================================================================
        // 2. RECORDING & VOICES (While you are recording)
        // =========================================================================
        HorizontalDivider(color = DriftColors.Hairline, thickness = 1.dp, modifier = Modifier.padding(vertical = 6.dp))
        MinimalSectionLabel("RECORDING & VOICES")

        HelpToggleRow(
            helpKey = "speaker_id",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Separate different speakers",
            helpText = "Labels each person's voice as Speaker 1, Speaker 2, and so on. Tap any speaker name in Library to replace it with their real name.",
            checked = settings.speakerIdEnabled,
            onCheckedChange = { v -> onUpdateSettings { it.copy(speakerIdEnabled = v) } }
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
                        text = "People in the room",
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
                    "Pick 2 for a one-on-one chat so Drift doesn't split two voices into extra speakers. Leave on AUTO when group sizes change."
                )
            }
        }

        HelpToggleRow(
            helpKey = "overlap_iso",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Handle overlapping voices",
            helpText = "Keeps the written text clearer when two people talk over each other at the same time.",
            checked = settings.isolateOverlappingSpeech,
            onCheckedChange = { v -> onUpdateSettings { it.copy(isolateOverlappingSpeech = v) } }
        )

        HelpToggleRow(
            helpKey = "trim_silence",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Skip long silences",
            helpText = "Leave OFF to record everything as-is. Turn ON to skip quiet dead air during long pauses so audio files stay smaller.",
            checked = settings.trimSilenceDuringCapture,
            onCheckedChange = { v -> onUpdateSettings { it.copy(trimSilenceDuringCapture = v) } }
        )

        HelpToggleRow(
            helpKey = "ding_dong",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Headphone button sounds",
            helpText = "Press your wired or Bluetooth headphone button once to pause (low tone) or resume (high tone) without pulling out your phone.",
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
                    text = "TEST SOUNDS",
                    color = DriftColors.InkBlack,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 1.sp
                )
            }
        }

        // =========================================================================
        // 3. NOTES & PHONE STORAGE (After you stop recording)
        // =========================================================================
        HorizontalDivider(color = DriftColors.Hairline, thickness = 1.dp, modifier = Modifier.padding(vertical = 6.dp))
        MinimalSectionLabel("NOTES & PHONE STORAGE")

        HelpToggleRow(
            helpKey = "auto_transcribe",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Turn recordings into text automatically",
            helpText = "Starts turning your audio into written text right after you stop recording. Everything runs on your phone—no internet needed.",
            checked = settings.autoTranscribeAfterCapture,
            onCheckedChange = { v -> onUpdateSettings { it.copy(autoTranscribeAfterCapture = v) } }
        )

        HelpToggleRow(
            helpKey = "auto_summarize",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Create automatic summaries",
            helpText = "Pulls out a coherent summary, key points, decisions, and to-do items with due dates after transcription finishes — then runs one sync to Google Drive so memory stays safe.",
            checked = settings.autoSummarizeAfterTranscript,
            onCheckedChange = { v -> onUpdateSettings { it.copy(autoSummarizeAfterTranscript = v) } }
        )

        Surface(
            color = DriftColors.IceWash.copy(alpha = 0.45f),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "ON-DEVICE AI SUMMARY MODEL",
                        color = DriftColors.BlueInk,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.9.sp
                    )
                    Text(
                        text = if (summaryModelReady) "READY · ~977 MB" else "OPTIONAL · ~977 MB",
                        color = if (summaryModelReady) DriftColors.BlueInk else DriftColors.InkBlack.copy(alpha = 0.55f),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Text(
                    text = "Uses Qwen3 1.7B locally (100% offline, $0) to write coherent summaries and detect action items. Loads only after transcription completes and frees RAM before syncing.",
                    color = DriftColors.InkBlack.copy(alpha = 0.78f),
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )
                if (lowRamForSummaryModel) {
                    Text(
                        text = "Phone RAM is tight — Drift will automatically fall back to quick drafts if available memory is low.",
                        color = DriftColors.BlueInk,
                        fontSize = 11.sp,
                        lineHeight = 16.sp
                    )
                }
                modelErrorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                    Text(
                        text = err,
                        color = DriftColors.BlueInk,
                        fontSize = 11.sp,
                        lineHeight = 16.sp
                    )
                }
                if (summaryModelReady) {
                    HelpToggleRow(
                        helpKey = "use_local_llm_summary",
                        openHelpKey = openHelpKey,
                        onToggleHelp = ::toggleHelp,
                        title = "Use AI model for summaries",
                        helpText = "Turn ON for coherent AI summaries and action items. Turn OFF to use instant lightweight drafts.",
                        checked = settings.useLocalLlmSummary,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(useLocalLlmSummary = v) } }
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        Text(
                            text = "REMOVE AI MODEL",
                            color = if (!isModelTransferBusy && !isAiStageRunning) {
                                DriftColors.BlueInk
                            } else {
                                DriftColors.InkBlack.copy(alpha = 0.35f)
                            },
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.7.sp,
                            modifier = Modifier
                                .clickable(enabled = !isModelTransferBusy && !isAiStageRunning) {
                                    onRemoveSummaryModel()
                                }
                                .padding(vertical = 4.dp, horizontal = 4.dp)
                        )
                    }
                } else {
                    OutlinedButton(
                        onClick = onDownloadSummaryModel,
                        enabled = !isModelTransferBusy && !isAiStageRunning,
                        border = BorderStroke(1.dp, DriftColors.InkBlack),
                        shape = RoundedCornerShape(20.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(36.dp)
                    ) {
                        Text(
                            text = if (isAiStageRunning) {
                                "WAIT FOR ACTIVE PROCESSING TO FINISH"
                            } else {
                                "DOWNLOAD AI SUMMARY MODEL (~977 MB)"
                            },
                            color = DriftColors.InkBlack,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.7.sp
                        )
                    }
                }
            }
        }

        HelpToggleRow(
            helpKey = "auto_delete",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Delete audio after text is saved",
            helpText = "Frees up phone storage by removing the audio file once Drift confirms your written transcript looks good. Leave OFF if you want to keep recordings.",
            checked = settings.autoDeleteAudioAfterValidation,
            onCheckedChange = { v -> onUpdateSettings { it.copy(autoDeleteAudioAfterValidation = v) } }
        )

        HelpToggleRow(
            helpKey = "charge_only",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Only process when plugged in",
            helpText = "Leave OFF to get written text right away on battery. Turn ON to save battery and wait until your phone is charging.",
            checked = settings.transcribeOnlyWhenCharging,
            onCheckedChange = { v -> onUpdateSettings { it.copy(transcribeOnlyWhenCharging = v) } }
        )

        HelpToggleRow(
            helpKey = "wifi_transcribe",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Only process on Wi-Fi",
            helpText = "Leave OFF to turn recordings into text anywhere (even offline). Turn ON if you only want background processing to run on Wi-Fi.",
            checked = settings.transcribeOnlyOnWifi,
            onCheckedChange = { v -> onUpdateSettings { it.copy(transcribeOnlyOnWifi = v) } }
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
                    text = "TURN $pendingChargeCount RECORDING${if (pendingChargeCount == 1) "" else "S"} INTO TEXT",
                    color = DriftColors.InkBlack,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.sp
                )
            }
        }

        // =========================================================================
        // 4. VIEW ON YOUR COMPUTER
        // =========================================================================
        HorizontalDivider(color = DriftColors.Hairline, thickness = 1.dp, modifier = Modifier.padding(vertical = 6.dp))
        MinimalSectionLabel("VIEW ON YOUR COMPUTER")

        HelpToggleRow(
            helpKey = "laptop_bridge",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Open notes on a laptop or computer",
            helpText = "Gives you a private web address and 6-digit PIN to type into your computer's browser (on the same Wi-Fi) so you can read, search, and save your notes—no download needed.",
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
                            text = "Type this address into your computer's browser (same Wi-Fi):",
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
                                        subject = "Drift Notes on Computer",
                                        body = "Open Drift on your computer (same Wi-Fi)\nAddress: ${laptopBridge.url}\nPIN: ${laptopBridge.pin}",
                                        chooserTitle = "Send link to computer"
                                    )
                                }
                            )
                        }
                    }
                }
            }
        }

        // =========================================================================
        // 5. MORE OPTIONS (Collapsed drawer for manual exports & power-user tools)
        // =========================================================================
        HorizontalDivider(color = DriftColors.Hairline, thickness = 1.dp, modifier = Modifier.padding(vertical = 6.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { showMoreOptions = !showMoreOptions }
                .padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "MORE OPTIONS",
                    color = DriftColors.BlueInk,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.2.sp
                )
                Text(
                    text = "Manual file saves, phone backup folder, custom Google Sheet",
                    color = DriftColors.InkBlack.copy(alpha = 0.6f),
                    fontSize = 12.sp
                )
            }
            Text(
                text = if (showMoreOptions) "HIDE" else "SHOW",
                color = DriftColors.BlueInk,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.7.sp
            )
        }

        AnimatedVisibility(visible = showMoreOptions) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // 5a. Save individual files manually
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
                            text = "SAVE INDIVIDUAL FILES MANUALLY",
                            color = DriftColors.BlueInk,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp
                        )
                        Text(
                            text = "Send one spreadsheet or full text report directly to the Google Drive app on your phone.",
                            color = DriftColors.InkBlack.copy(alpha = 0.7f),
                            fontSize = 11.sp,
                            lineHeight = 16.sp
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
                                    text = "MEETINGS LIST",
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
                                    text = "TO-DO LIST",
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
                                text = "SAVE FULL REPORT (.TXT)",
                                color = DriftColors.BlueInk,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                // 5b. Save a copy to a phone folder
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
                            text = "SAVE A COPY TO A PHONE FOLDER",
                            color = DriftColors.BlueInk,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp
                        )
                        Text(
                            text = "Keep an extra offline copy of your meetings list, to-do list, and full report in any folder on this phone.",
                            color = DriftColors.InkBlack.copy(alpha = 0.7f),
                            fontSize = 11.sp,
                            lineHeight = 16.sp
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
                                    Text("UPDATE NOW", color = DriftColors.InkBlack, fontSize = 10.sp, fontWeight = FontWeight.Bold)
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
                                    Text("REMOVE", color = DriftColors.InkBlack.copy(alpha = 0.65f), fontSize = 10.sp)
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

                // 5c. Custom Google Sheet (Advanced / Apps Script)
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
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showCustomSheetsSetup = !showCustomSheetsSetup },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "CONNECT A CUSTOM GOOGLE SHEET (ADVANCED)",
                                color = DriftColors.BlueInk,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.9.sp,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = if (showCustomSheetsSetup) "HIDE" else "SETUP",
                                color = DriftColors.BlueInk,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        AnimatedVisibility(visible = showCustomSheetsSetup) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                HelpToggleRow(
                                    helpKey = "sheets_sync",
                                    openHelpKey = openHelpKey,
                                    onToggleHelp = ::toggleHelp,
                                    title = "Turn on live Google Sheet sync",
                                    helpText = "Optional power-user feature that automatically adds rows into a custom Google Sheet and creates Google Docs using a small script.",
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
                                                    text = "SETUP STEPS",
                                                    color = DriftColors.BlueInk,
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    letterSpacing = 1.sp
                                                )
                                                Text(
                                                    text = "1. On your computer open sheets.new → Extensions → Apps Script.\n" +
                                                        "2. Paste the Drift script → Deploy → New deployment → Web app (Execute as: Me, Access: Anyone).\n" +
                                                        "3. Paste the Web App link below and tap TEST.",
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
                                                                subject = "Drift Google Sheet Script",
                                                                body = "Paste into sheets.new -> Extensions -> Apps Script -> Deploy as Web App:\n\n$script",
                                                                chooserTitle = "Send setup script to computer"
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
                                                            text = "SEND TO COMPUTER",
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
                                            title = "Only sync sheet when plugged in",
                                            helpText = "Leave OFF to update on battery. Turn ON to wait until your phone is charging.",
                                            checked = settings.syncRequireCharging,
                                            onCheckedChange = { v -> onUpdateSettings { it.copy(syncRequireCharging = v) } }
                                        )

                                        HelpToggleRow(
                                            helpKey = "sync_wifi",
                                            openHelpKey = openHelpKey,
                                            onToggleHelp = ::toggleHelp,
                                            title = "Only sync sheet on Wi-Fi",
                                            helpText = "Leave ON to wait for Wi-Fi. Turn OFF to allow updates over cellular data too.",
                                            checked = settings.syncWifiOnly,
                                            onCheckedChange = { v -> onUpdateSettings { it.copy(syncWifiOnly = v) } }
                                        )

                                        OutlinedTextField(
                                            value = settings.cloudSyncWebhookUrl,
                                            onValueChange = { url ->
                                                webhookTestResult = null
                                                onUpdateSettings { it.copy(cloudSyncWebhookUrl = url.trim()) }
                                            },
                                            label = { Text("Google Web App link", fontSize = 12.sp) },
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
                                            label = { Text("Optional passphrase (included in script)", fontSize = 12.sp) },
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
                    }
                }

                // 5d. Developer / Publisher Google Sign-In & Diagnostics Log
                var copiedDiagnosticsBanner by remember { mutableStateOf(false) }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showDeveloperSetupInfo = !showDeveloperSetupInfo }
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Developer setup & diagnostics log",
                        color = DriftColors.InkBlack.copy(alpha = 0.6f),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = if (showDeveloperSetupInfo) "HIDE" else "SHOW",
                        color = DriftColors.BlueInk,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.6.sp
                    )
                }

                AnimatedVisibility(visible = showDeveloperSetupInfo) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(
                                    ClipData.newPlainText(
                                        "Drift Diagnostics Log",
                                        com.drift.recorder.data.DriftLog.dumpText()
                                    )
                                )
                                copiedDiagnosticsBanner = true
                            },
                            border = BorderStroke(1.dp, DriftColors.InkBlack),
                            shape = RoundedCornerShape(18.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(36.dp)
                        ) {
                            Text(
                                text = if (copiedDiagnosticsBanner) {
                                    "DIAGNOSTICS LOG COPIED ✓"
                                } else {
                                    "COPY DIAGNOSTICS LOG (${com.drift.recorder.data.DriftLog.entryCount()})"
                                },
                                color = DriftColors.InkBlack,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.7.sp
                            )
                        }

                        OAuthDeveloperSetupCard(
                            packageName = context.packageName,
                            appSha1 = appSha1,
                            copiedSha1Banner = copiedSha1Banner,
                            onCopySha1 = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("Drift APK SHA-1", appSha1))
                                copiedSha1Banner = true
                            }
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        HorizontalDivider(color = DriftColors.Hairline, thickness = 1.dp)
        Text(
            text = "Drift v${BuildConfig.VERSION_NAME} · Waiting for text: $pendingChargeCount · Space freed: ${formatFreed(totalBytesFreed)}",
            color = DriftColors.InkBlack.copy(alpha = 0.45f),
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            modifier = Modifier.padding(top = 6.dp, bottom = 12.dp)
        )
    }
}

@Composable
private fun OAuthDeveloperSetupCard(
    packageName: String,
    appSha1: String,
    copiedSha1Banner: Boolean,
    onCopySha1: () -> Unit
) {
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
                text = "APP PUBLISHER GOOGLE OAUTH SETUP",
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
                text = "Package: $packageName\nScope:   ${GoogleDriveApiClient.DRIVE_SCOPE}\nSHA-1:   $appSha1",
                color = DriftColors.InkBlack,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                lineHeight = 15.sp
            )
            OutlinedButton(
                onClick = onCopySha1,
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
