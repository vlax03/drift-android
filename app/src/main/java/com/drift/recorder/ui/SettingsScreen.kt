package com.drift.recorder.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drift.recorder.data.DriftSettings

@Composable
fun SettingsScreen(
    settings: DriftSettings,
    pendingChargeCount: Int,
    pendingSyncCount: Int,
    totalBytesFreed: Long,
    onUpdateSettings: ((DriftSettings) -> DriftSettings) -> Unit,
    onTranscribeNow: () -> Unit,
    onSyncNow: () -> Unit,
    onTestDingDong: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DriftColors.CanvasWhite)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "SETTINGS",
            color = DriftColors.InkBlack,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.4.sp
        )

        Surface(
            color = DriftColors.IceWash,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(
                    text = "STORAGE & QUEUE SUMMARY",
                    color = DriftColors.BlueInk,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Pending transcription: $pendingChargeCount · Pending cloud sync: $pendingSyncCount · Audio freed: ${formatFreed(totalBytesFreed)}",
                    color = DriftColors.InkBlack,
                    fontSize = 13.sp,
                    lineHeight = 18.sp
                )
            }
        }

        SectionHeader("BATTERY & LOCAL TRANSCRIPTION")

        SettingToggleRow(
            title = "Transcribe only when plugged in",
            subtitle = "Records with tiny 640 KB VAD all day, then automatically runs Pyannote 3.0 + Parakeet TDT 0.6B v2 when connected to power.",
            checked = settings.transcribeOnlyWhenCharging,
            onCheckedChange = { v -> onUpdateSettings { it.copy(transcribeOnlyWhenCharging = v) } }
        )

        SettingToggleRow(
            title = "Require Wi-Fi for background transcription",
            subtitle = "Wait for Wi-Fi alongside power before kicking off background transcription & optional cloud sync.",
            checked = settings.transcribeOnlyOnWifi,
            onCheckedChange = { v -> onUpdateSettings { it.copy(transcribeOnlyOnWifi = v) } }
        )

        SettingToggleRow(
            title = "Auto-delete audio after validation",
            subtitle = "OFF (default): Keeps audio files until you manually delete them in Library so you can listen or re-transcribe anytime.",
            checked = settings.autoDeleteAudioAfterValidation,
            onCheckedChange = { v -> onUpdateSettings { it.copy(autoDeleteAudioAfterValidation = v) } }
        )

        SettingToggleRow(
            title = "Trim silence while recording",
            subtitle = "Skips dead air using Silero VAD with 480 ms pre-roll so all-day capture uses ~75% less storage.",
            checked = settings.trimSilenceDuringCapture,
            onCheckedChange = { v -> onUpdateSettings { it.copy(trimSilenceDuringCapture = v) } }
        )

        HorizontalDivider(color = DriftColors.Hairline, thickness = 1.dp)
        SectionHeader("SPEAKER DIARIZATION & OVERLAP ISOLATION")

        SettingToggleRow(
            title = "Identify speakers (Pyannote 3.0 + ERes2Net)",
            subtitle = "Separates speakers globally across the conversation and excludes overlapped frames from voiceprints.",
            checked = settings.speakerIdEnabled,
            onCheckedChange = { v -> onUpdateSettings { it.copy(speakerIdEnabled = v) } }
        )

        SettingToggleRow(
            title = "Isolate overlapping speech (VoxLock)",
            subtitle = "When people talk over each other, isolates each speaker's voice separately before transcription for much higher accuracy.",
            checked = settings.isolateOverlappingSpeech,
            onCheckedChange = { v -> onUpdateSettings { it.copy(isolateOverlappingSpeech = v) } }
        )

        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Expected speakers in conversation",
                color = DriftColors.InkBlack,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = "Choose 2 for 1-on-1 conversations, or AUTO to detect speaker count automatically.",
                color = DriftColors.InkBlack.copy(alpha = 0.6f),
                fontSize = 12.sp
            )
            Spacer(Modifier.height(8.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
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
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp)
                        )
                    }
                }
            }
        }

        if (pendingChargeCount > 0) {
            OutlinedButton(
                onClick = onTranscribeNow,
                border = BorderStroke(1.dp, DriftColors.InkBlack),
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "TRANSCRIBE $pendingChargeCount PENDING NOW",
                    color = DriftColors.InkBlack,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.sp
                )
            }
        }

        HorizontalDivider(color = DriftColors.Hairline, thickness = 1.dp)
        SectionHeader("HEADPHONES & AUDIO CUES")

        SettingToggleRow(
            title = "Ding / Dong headset cues",
            subtitle = "Single press on Bluetooth or wired headphone action button toggles Pause / Resume with Ding (start) and Dong (pause) chimes.",
            checked = settings.audioCuesEnabled,
            onCheckedChange = { v -> onUpdateSettings { it.copy(audioCuesEnabled = v) } }
        )

        OutlinedButton(
            onClick = onTestDingDong,
            border = BorderStroke(1.dp, DriftColors.Hairline),
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = "TEST DING / DONG CHIMES",
                color = DriftColors.InkBlack,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.8.sp
            )
        }

        HorizontalDivider(color = DriftColors.Hairline, thickness = 1.dp)
        SectionHeader("GOOGLE WORKSPACE / SHEETS CLOUD SYNC")

        SettingToggleRow(
            title = "Enable Google Workspace / Sheets sync",
            subtitle = "Uploads verified local transcripts as timestamped ledger rows to your Google Sheets Apps Script webhook (see docs/GOOGLE_SHEETS_SYNC.md).",
            checked = settings.cloudSyncEnabled,
            onCheckedChange = { v -> onUpdateSettings { it.copy(cloudSyncEnabled = v) } }
        )

        SettingToggleRow(
            title = "Require power (charging) to sync",
            subtitle = if (settings.syncRequireCharging) {
                "ON: Syncs only when plugged in + internet is connected."
            } else {
                "OFF: Uses battery reserve to sync as soon as internet is available."
            },
            checked = settings.syncRequireCharging,
            onCheckedChange = { v -> onUpdateSettings { it.copy(syncRequireCharging = v) } }
        )

        SettingToggleRow(
            title = "Wi-Fi only (block cellular / SIM data)",
            subtitle = if (settings.syncWifiOnly) {
                "Wi-Fi ONLY: Never uses cellular / SIM data to send transcripts."
            } else {
                "Wi-Fi + CELLULAR: Allows SIM card mobile data when away from Wi-Fi."
            },
            checked = settings.syncWifiOnly,
            onCheckedChange = { v -> onUpdateSettings { it.copy(syncWifiOnly = v) } }
        )

        OutlinedTextField(
            value = settings.cloudSyncWebhookUrl,
            onValueChange = { url -> onUpdateSettings { it.copy(cloudSyncWebhookUrl = url) } },
            label = { Text("Google Apps Script Webhook URL", fontSize = 12.sp) },
            placeholder = { Text("https://script.google.com/macros/s/.../exec", fontSize = 12.sp) },
            singleLine = true,
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = DriftColors.InkBlack,
                unfocusedBorderColor = DriftColors.Hairline
            ),
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = settings.cloudSyncSecret,
            onValueChange = { sec -> onUpdateSettings { it.copy(cloudSyncSecret = sec) } },
            label = { Text("Optional Shared Secret", fontSize = 12.sp) },
            singleLine = true,
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = DriftColors.InkBlack,
                unfocusedBorderColor = DriftColors.Hairline
            ),
            modifier = Modifier.fillMaxWidth()
        )

        if (settings.cloudSyncEnabled && settings.cloudSyncWebhookUrl.isNotBlank()) {
            OutlinedButton(
                onClick = onSyncNow,
                border = BorderStroke(1.dp, DriftColors.InkBlack),
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = if (pendingSyncCount > 0) "SYNC $pendingSyncCount VERIFIED NOW" else "TEST / SYNC NOW",
                    color = DriftColors.InkBlack,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.sp
                )
            }
        }

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        color = DriftColors.BlueInk,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.sp,
        modifier = Modifier.padding(top = 4.dp)
    )
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp)
        ) {
            Text(
                text = title,
                color = DriftColors.InkBlack,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                color = DriftColors.InkBlack.copy(alpha = 0.6f),
                fontSize = 12.sp,
                lineHeight = 16.sp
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
}

private fun formatFreed(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    if (bytes < 1024L * 1024L) return "${bytes / 1024L} KB"
    return "%.1f MB".format(bytes / (1024.0 * 1024.0))
}
