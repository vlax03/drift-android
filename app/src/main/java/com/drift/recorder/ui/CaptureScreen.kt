package com.drift.recorder.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drift.recorder.audio.CaptureState
import kotlin.math.PI
import kotlin.math.sin

object DriftColors {
    val CanvasWhite = Color(0xFFFFFFFF)
    val InkBlack = Color(0xFF0A0A0A)
    val IceWash = Color(0xFFDFF0FF)
    val AcousticBlue = Color(0xFF7CC4FA)
    val BlueInk = Color(0xFF2B6CB0)
    val Hairline = Color(0xFFE6E6E6)
}

@Composable
fun CaptureScreen(
    state: CaptureState,
    modelsReady: Boolean,
    isDownloadingModels: Boolean,
    modelStatusText: String?,
    modelProgress: Float,
    pendingChargeCount: Int,
    onDownloadModels: () -> Unit,
    onStartOrTogglePause: () -> Unit,
    onFinishSession: () -> Unit
) {
    val listState = rememberLazyListState()

    LaunchedEffect(state.chunks.size) {
        if (state.chunks.isNotEmpty()) {
            listState.animateScrollToItem(state.chunks.lastIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DriftColors.CanvasWhite)
            .padding(horizontal = 24.dp, vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = DriftColors.InkBlack,
                shape = CircleShape
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .background(
                                when {
                                    state.isPausedByUser -> DriftColors.Hairline
                                    state.isSpeechActive -> DriftColors.AcousticBlue
                                    else -> DriftColors.CanvasWhite
                                },
                                CircleShape
                            )
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = state.inputLabel,
                        color = DriftColors.CanvasWhite,
                        fontSize = 11.sp,
                        letterSpacing = 1.2.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            Surface(
                color = DriftColors.IceWash,
                shape = CircleShape
            ) {
                Text(
                    text = if (state.isChargeOnlyMode) "CHARGE-ONLY AI" else "LIVE EN + SPEAKERS",
                    color = DriftColors.BlueInk,
                    fontSize = 10.sp,
                    letterSpacing = 0.9.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        Text(
            text = formatElapsed(state.elapsedMs),
            color = DriftColors.InkBlack,
            fontSize = 46.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-1).sp
        )

        if (state.hasActiveSession) {
            Text(
                text = when {
                    state.isPausedByUser -> "PAUSED · PRESS HEADPHONE BUTTON TO RESUME"
                    state.isPausedByFocus -> "PAUSED BY SYSTEM AUDIO FOCUS"
                    else -> "SPEECH SAVED ${formatElapsed(state.speechSavedMs)} · HEADSET BUTTON ARMED"
                },
                color = DriftColors.BlueInk,
                fontSize = 11.sp,
                letterSpacing = 0.8.sp,
                fontWeight = FontWeight.Medium
            )
        } else if (pendingChargeCount > 0) {
            Text(
                text = "$pendingChargeCount RECORDING${if (pendingChargeCount == 1) "" else "S"} WAITING FOR CHARGER",
                color = DriftColors.BlueInk,
                fontSize = 11.sp,
                letterSpacing = 0.8.sp,
                fontWeight = FontWeight.Medium
            )
        }

        Spacer(Modifier.height(12.dp))

        AcousticHorizonWave(
            amplitude = state.rmsAmplitude,
            isActive = state.isRecording && !state.isPausedByUser,
            modifier = Modifier
                .fillMaxWidth()
                .height(155.dp)
        )

        if (!modelsReady) {
            Surface(
                color = DriftColors.IceWash,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        text = modelStatusText
                            ?: "Download local Parakeet TDT 0.6B v2 + Pyannote Speaker ID + VoxLock overlap models once (~740 MB).",
                        color = DriftColors.InkBlack,
                        fontSize = 13.sp,
                        lineHeight = 18.sp
                    )
                    if (isDownloadingModels) {
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { modelProgress },
                            color = DriftColors.BlueInk,
                            trackColor = DriftColors.CanvasWhite,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        } else if (!state.statusNote.isNullOrBlank()) {
            Text(
                text = state.statusNote,
                color = DriftColors.BlueInk,
                fontSize = 12.sp,
                modifier = Modifier.padding(bottom = 8.dp)
            )
        }

        HorizontalDivider(color = DriftColors.Hairline, thickness = 1.dp)

        if (state.hasActiveSession && state.isChargeOnlyMode) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = if (state.isPausedByUser) "Recording Paused" else "All-Day Low-Power Capture Active",
                        color = DriftColors.InkBlack,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Only Silero VAD is active. Full English transcription, speaker labeling, validation, and safe audio cleanup run automatically when plugged in.",
                        color = DriftColors.InkBlack.copy(alpha = 0.6f),
                        fontSize = 13.sp,
                        lineHeight = 19.sp
                    )
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                items(state.chunks) { chunk ->
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = chunk.speakerLabel.uppercase(),
                            color = DriftColors.BlueInk,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = chunk.originalText,
                            color = DriftColors.InkBlack,
                            fontSize = 16.sp,
                            lineHeight = 23.sp,
                            fontWeight = FontWeight.Normal
                        )
                    }
                }
            }
        }

        if (!state.hasActiveSession) {
            Button(
                onClick = { if (!modelsReady && !isDownloadingModels) onDownloadModels() else onStartOrTogglePause() },
                enabled = !isDownloadingModels,
                colors = ButtonDefaults.buttonColors(
                    containerColor = DriftColors.InkBlack,
                    contentColor = DriftColors.CanvasWhite
                ),
                shape = RoundedCornerShape(32.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(58.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .background(color = DriftColors.AcousticBlue, shape = CircleShape)
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = when {
                        isDownloadingModels -> "DOWNLOADING MODELS..."
                        !modelsReady -> "DOWNLOAD ENGLISH MODELS"
                        else -> "START CAPTURE"
                    },
                    fontSize = 13.sp,
                    letterSpacing = 1.4.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onStartOrTogglePause,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (state.isPausedByUser) DriftColors.InkBlack else DriftColors.IceWash,
                        contentColor = if (state.isPausedByUser) DriftColors.CanvasWhite else DriftColors.InkBlack
                    ),
                    shape = RoundedCornerShape(32.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(56.dp)
                ) {
                    Text(
                        text = if (state.isPausedByUser) "RESUME" else "PAUSE",
                        fontSize = 13.sp,
                        letterSpacing = 1.3.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                OutlinedButton(
                    onClick = onFinishSession,
                    border = BorderStroke(1.5.dp, DriftColors.InkBlack),
                    shape = RoundedCornerShape(32.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(56.dp)
                ) {
                    Text(
                        text = "FINISH & SAVE",
                        color = DriftColors.InkBlack,
                        fontSize = 13.sp,
                        letterSpacing = 1.2.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
fun AcousticHorizonWave(
    amplitude: Float,
    isActive: Boolean,
    modifier: Modifier = Modifier
) {
    val smoothedAmp by animateFloatAsState(
        targetValue = if (isActive) amplitude.coerceIn(0.02f, 1f) else 0f,
        animationSpec = tween(durationMillis = 90),
        label = "rms"
    )

    var phase by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(isActive) {
        while (isActive) {
            withFrameNanos { phase += 0.14f }
        }
    }

    Canvas(modifier = modifier) {
        val midY = size.height / 2f
        val center = Offset(size.width / 2f, midY)

        val baseRadius = 24.dp.toPx()
        for (ring in 1..3) {
            drawCircle(
                color = DriftColors.IceWash.copy(alpha = (0.75f / ring)),
                radius = baseRadius + (ring * 22.dp.toPx() * (0.4f + smoothedAmp)),
                center = center
            )
        }

        drawCircle(
            color = DriftColors.AcousticBlue.copy(alpha = 0.45f + smoothedAmp * 0.4f),
            radius = baseRadius * (0.75f + smoothedAmp * 0.25f),
            center = center
        )

        for (layer in 0..2) {
            val path = Path()
            val maxWaveHeight = size.height * 0.34f * smoothedAmp * (1f - layer * 0.22f)
            val freq = 2.5f + layer * 0.8f
            val steps = 120

            for (i in 0..steps) {
                val fraction = i / steps.toFloat()
                val x = fraction * size.width
                val envelope = sin(fraction * PI).toFloat()
                val y = midY + sin((fraction * freq * 2 * PI) + phase + layer).toFloat() * maxWaveHeight * envelope
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }

            drawPath(
                path = path,
                color = DriftColors.AcousticBlue.copy(alpha = 0.9f - layer * 0.28f),
                style = Stroke(width = (2.2f - layer * 0.5f).dp.toPx(), cap = StrokeCap.Round)
            )
        }
    }
}

private fun formatElapsed(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val mins = totalSec / 60
    val secs = totalSec % 60
    return "%02d:%02d".format(mins, secs)
}
