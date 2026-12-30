package com.drift.recorder.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drift.recorder.ai.ModelManager
import com.drift.recorder.ai.ModelManagerState
import com.drift.recorder.ai.ModelTransferKind
import com.drift.recorder.data.DeviceConditions
import com.drift.recorder.data.DriftSettings

data class PendingTranscribePrompt(
    val recordingId: String?,
    val title: String,
    val forceRestart: Boolean,
    val conditions: DeviceConditions
)

/**
 * Full-screen modal lock displayed while Standard or Heavy ONNX models are downloading,
 * unpacking, or being removed. Consumes all touch and back events so recording, playback,
 * tab navigation, and transcription cannot run concurrently and corrupt files.
 */
@Composable
fun ModelTransferLockOverlay(
    modelState: ModelManagerState,
    onCancelDownload: () -> Unit
) {
    BackHandler(enabled = true) {
        // Intentionally swallow Back while transfer is active; user can tap Cancel Download explicitly.
    }

    val title = when (modelState.transferKind) {
        ModelTransferKind.DOWNLOADING_HEAVY -> "DOWNLOADING HEAVY MODEL"
        ModelTransferKind.PREPARING_STANDARD -> "PREPARING STANDARD MODEL"
        ModelTransferKind.REMOVING_HEAVY -> "REMOVING HEAVY MODEL"
        ModelTransferKind.DOWNLOADING_SUMMARY -> "DOWNLOADING AI SUMMARY MODEL"
        ModelTransferKind.REMOVING_SUMMARY -> "REMOVING AI SUMMARY MODEL"
        ModelTransferKind.NONE -> "UPDATING MODELS"
    }
    val isRemoving = modelState.transferKind == ModelTransferKind.REMOVING_HEAVY ||
        modelState.transferKind == ModelTransferKind.REMOVING_SUMMARY
    val isCancellableDownload = modelState.transferKind == ModelTransferKind.DOWNLOADING_HEAVY ||
        modelState.transferKind == ModelTransferKind.DOWNLOADING_SUMMARY

    val pct = (modelState.progress * 100f).toInt().coerceIn(0, 100)
    val sizeText = ModelManager.formatTransferSize(modelState.bytesTransferred, modelState.totalBytes)
    val fileCountText = if (modelState.totalFiles > 0) {
        val currentFileIdx = (modelState.completedFiles + 1).coerceAtMost(modelState.totalFiles)
        "File $currentFileIdx of ${modelState.totalFiles}"
    } else ""

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(DriftColors.InkBlack.copy(alpha = 0.52f))
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = {}
            )
            .padding(horizontal = 24.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            color = DriftColors.CanvasWhite,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, DriftColors.Hairline),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = title,
                    color = DriftColors.BlueInk,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.2.sp
                )

                Text(
                    text = "App controls are temporarily locked while model files are updated so recordings and model weights stay safe and uncorrupted.",
                    color = DriftColors.InkBlack.copy(alpha = 0.8f),
                    fontSize = 13.sp,
                    lineHeight = 19.sp
                )

                if (isRemoving) {
                    LinearProgressIndicator(
                        color = DriftColors.BlueInk,
                        trackColor = DriftColors.IceWash,
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    LinearProgressIndicator(
                        progress = { modelState.progress.coerceIn(0f, 1f) },
                        color = DriftColors.BlueInk,
                        trackColor = DriftColors.IceWash,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = buildString {
                            if (fileCountText.isNotEmpty()) append(fileCountText)
                            if (sizeText.isNotEmpty()) {
                                if (isNotEmpty()) append(" · ")
                                append(sizeText)
                            }
                        },
                        color = DriftColors.InkBlack.copy(alpha = 0.65f),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp
                    )
                    if (!isRemoving) {
                        Text(
                            text = "$pct%",
                            color = DriftColors.InkBlack,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                modelState.statusText?.takeIf { it.isNotBlank() }?.let { status ->
                    Text(
                        text = status,
                        color = DriftColors.BlueInk,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                }

                if (isCancellableDownload) {
                    Spacer(Modifier.height(2.dp))
                    OutlinedButton(
                        onClick = onCancelDownload,
                        border = BorderStroke(1.dp, DriftColors.InkBlack),
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(42.dp)
                    ) {
                        Text(
                            text = "CANCEL DOWNLOAD",
                            color = DriftColors.InkBlack,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.9.sp
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun TranscribeRequirementsDialog(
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
