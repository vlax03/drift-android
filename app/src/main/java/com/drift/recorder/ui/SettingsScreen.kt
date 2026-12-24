package com.drift.recorder.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drift.recorder.BuildConfig
import com.drift.recorder.data.DriftSettings
import com.drift.recorder.data.InputValidator

@Composable
fun SettingsScreen(
    settings: DriftSettings,
    pendingChargeCount: Int,
    pendingSyncCount: Int,
    totalBytesFreed: Long,
    heavyModelReady: Boolean,
    lowRamForHeavy: Boolean,
    isDownloadingHeavy: Boolean,
    heavyProgress: Float,
    heavyStatusText: String?,
    onUpdateSettings: ((DriftSettings) -> DriftSettings) -> Unit,
    onDownloadHeavyModel: () -> Unit,
    onRemoveHeavyModel: () -> Unit,
    onTranscribeNow: () -> Unit,
    onSyncNow: () -> Unit,
    onTestDingDong: () -> Unit
) {
    var openHelpKey by remember { mutableStateOf<String?>(null) }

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

        MinimalSectionLabel("TRANSCRIPTION")

        HelpToggleRow(
            helpKey = "charge_only",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Transcribe on power only",
            helpText = "Records with minimal battery all day, then automatically transcribes in the background whenever your phone is plugged in. Example: record meetings all day, plug in at night, wake up to finished transcripts.",
            checked = settings.transcribeOnlyWhenCharging,
            onCheckedChange = { v -> onUpdateSettings { it.copy(transcribeOnlyWhenCharging = v) } }
        )

        HelpToggleRow(
            helpKey = "wifi_transcribe",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Require Wi-Fi for background jobs",
            helpText = "Waits until Wi-Fi is connected alongside power before starting automatic background transcription and cloud sync.",
            checked = settings.transcribeOnlyOnWifi,
            onCheckedChange = { v -> onUpdateSettings { it.copy(transcribeOnlyOnWifi = v) } }
        )

        HelpToggleRow(
            helpKey = "trim_silence",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Trim silence",
            helpText = "Skips dead air while keeping a 0.5s pre-roll before speech starts. Example: a 20-minute recording with 30% silence uses ~25 MB instead of ~37 MB.",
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

        // Accuracy model tier selector (Standard INT8 vs Heavy FP16 >1 GB RAM)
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
                        text = "Accuracy model",
                        color = DriftColors.InkBlack,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.width(6.dp))
                    HelpBubble(
                        active = openHelpKey == "asr_tier",
                        onClick = { toggleHelp("asr_tier") }
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(false to "STD", true to "HEAVY").forEach { (heavy, label) ->
                        val selected = settings.useHeavyAsrModel == heavy
                        Surface(
                            color = if (selected) DriftColors.InkBlack else DriftColors.IceWash,
                            shape = CircleShape,
                            modifier = Modifier.clickable {
                                onUpdateSettings { it.copy(useHeavyAsrModel = heavy) }
                            }
                        ) {
                            Text(
                                text = label,
                                color = if (selected) DriftColors.CanvasWhite else DriftColors.BlueInk,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                            )
                        }
                    }
                }
            }
            AnimatedVisibility(visible = openHelpKey == "asr_tier") {
                HelpCallout(
                    "STD uses Parakeet INT8 (~800 MB RAM). HEAVY uses full-precision Parakeet FP16 (~1.2 GB download, ~1.6 GB RAM) with zero quantization loss for higher accuracy on phones with extra RAM."
                )
            }

            if (settings.useHeavyAsrModel && lowRamForHeavy) {
                Text(
                    text = "Phone RAM is tight for FP16 — Drift will auto-fall back to STD if needed.",
                    color = DriftColors.BlueInk,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 2.dp, bottom = 2.dp)
                )
            }

            if (settings.useHeavyAsrModel && !heavyModelReady) {
                Spacer(Modifier.height(4.dp))
                if (isDownloadingHeavy) {
                    Text(
                        text = heavyStatusText ?: "Downloading heavy FP16 model...",
                        color = DriftColors.BlueInk,
                        fontSize = 11.sp
                    )
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(
                        progress = { heavyProgress },
                        color = DriftColors.BlueInk,
                        trackColor = DriftColors.IceWash,
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    Text(
                        text = heavyStatusText?.takeIf { it.isNotBlank() }
                            ?: "Using STD until Heavy model is downloaded.",
                        color = DriftColors.BlueInk,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(bottom = 4.dp)
                    )
                    OutlinedButton(
                        onClick = onDownloadHeavyModel,
                        border = BorderStroke(1.dp, DriftColors.InkBlack),
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "DOWNLOAD HEAVY MODEL (~1.2 GB)",
                            color = DriftColors.InkBlack,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.8.sp
                        )
                    }
                }
            } else if (heavyModelReady) {
                OutlinedButton(
                    onClick = onRemoveHeavyModel,
                    enabled = !isDownloadingHeavy,
                    border = BorderStroke(1.dp, DriftColors.Hairline),
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                ) {
                    Text(
                        text = "REMOVE HEAVY MODEL (FREE ~1.2 GB)",
                        color = DriftColors.InkBlack.copy(alpha = 0.7f),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 0.8.sp
                    )
                }
            }
        }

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
            helpText = "Separates voices into Speaker 1, Speaker 2, etc. Tap any speaker name in Library to rename them (e.g. Speaker 1 -> Alex).",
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

        // Expected speakers selector row with ? help bubble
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
        MinimalSectionLabel("CLOUD SYNC")

        HelpToggleRow(
            helpKey = "sheets_sync",
            openHelpKey = openHelpKey,
            onToggleHelp = ::toggleHelp,
            title = "Google Sheets sync",
            helpText = "Appends verified transcripts as dated ledger rows to your Google Sheet via a free Apps Script webhook (see docs/GOOGLE_SHEETS_SYNC.md).",
            checked = settings.cloudSyncEnabled,
            onCheckedChange = { v -> onUpdateSettings { it.copy(cloudSyncEnabled = v) } }
        )

        AnimatedVisibility(visible = settings.cloudSyncEnabled) {
            val webhookErr = InputValidator.validateWebhookError(settings.cloudSyncWebhookUrl)
            val webhookValid = InputValidator.isValidHttpsWebhookUrl(settings.cloudSyncWebhookUrl)

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HelpToggleRow(
                    helpKey = "sync_power",
                    openHelpKey = openHelpKey,
                    onToggleHelp = ::toggleHelp,
                    title = "Require power to sync",
                    helpText = "ON waits until plugged in before uploading. Turn OFF to allow syncing on battery reserve whenever internet is connected.",
                    checked = settings.syncRequireCharging,
                    onCheckedChange = { v -> onUpdateSettings { it.copy(syncRequireCharging = v) } }
                )

                HelpToggleRow(
                    helpKey = "sync_wifi",
                    openHelpKey = openHelpKey,
                    onToggleHelp = ::toggleHelp,
                    title = "Wi-Fi only",
                    helpText = "ON blocks cellular/SIM data so transcripts only sync on Wi-Fi. Turn OFF to allow mobile data uploads.",
                    checked = settings.syncWifiOnly,
                    onCheckedChange = { v -> onUpdateSettings { it.copy(syncWifiOnly = v) } }
                )

                OutlinedTextField(
                    value = settings.cloudSyncWebhookUrl,
                    onValueChange = { url -> onUpdateSettings { it.copy(cloudSyncWebhookUrl = url.trim()) } },
                    label = { Text("Webhook URL", fontSize = 12.sp) },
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
                    onValueChange = { sec -> onUpdateSettings { it.copy(cloudSyncSecret = sec.trim()) } },
                    label = { Text("Secret (optional)", fontSize = 12.sp) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = DriftColors.InkBlack,
                        unfocusedBorderColor = DriftColors.Hairline
                    ),
                    modifier = Modifier.fillMaxWidth()
                )

                if (settings.cloudSyncWebhookUrl.isNotBlank()) {
                    OutlinedButton(
                        onClick = onSyncNow,
                        enabled = webhookValid,
                        border = BorderStroke(
                            1.dp,
                            if (webhookValid) DriftColors.InkBlack else DriftColors.Hairline
                        ),
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = if (pendingSyncCount > 0) "SYNC $pendingSyncCount NOW" else "SYNC NOW",
                            color = if (webhookValid) DriftColors.InkBlack else DriftColors.InkBlack.copy(alpha = 0.35f),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 1.sp
                        )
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
