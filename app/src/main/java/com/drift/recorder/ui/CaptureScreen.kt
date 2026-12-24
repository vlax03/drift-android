package com.drift.recorder.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import com.drift.recorder.ai.SUPPORTED_TARGET_LANGUAGES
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
    onSelectLanguage: (String?) -> Unit,
    onDownloadModels: () -> Unit,
    onToggleRecord: () -> Unit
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
            .padding(horizontal = 24.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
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
                            if (state.isSpeechActive) DriftColors.AcousticBlue else DriftColors.CanvasWhite,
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

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SUPPORTED_TARGET_LANGUAGES.forEach { option ->
                val selected = state.targetLanguageCode == option.code
                Surface(
                    color = if (selected) DriftColors.IceWash else DriftColors.CanvasWhite,
                    shape = CircleShape,
                    modifier = Modifier.clickable { onSelectLanguage(option.code) }
                ) {
                    Text(
                        text = option.label,
                        color = if (selected) DriftColors.BlueInk else DriftColors.InkBlack.copy(alpha = 0.45f),
                        fontSize = 11.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        letterSpacing = 0.8.sp,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        Text(
            text = formatElapsed(state.elapsedMs),
            color = DriftColors.InkBlack,
            fontSize = 46.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-1).sp
        )

        Spacer(Modifier.height(12.dp))

        AcousticHorizonWave(
            amplitude = state.rmsAmplitude,
            isActive = state.isRecording,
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
                        text = modelStatusText ?: "Download local speech models once (~120 MB) for offline transcription.",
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

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            items(state.chunks) { chunk ->
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = chunk.originalText,
                        color = DriftColors.InkBlack,
                        fontSize = 16.sp,
                        lineHeight = 23.sp,
                        fontWeight = FontWeight.Normal
                    )
                    if (!chunk.translatedText.isNullOrBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = chunk.translatedText,
                            color = DriftColors.BlueInk,
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }
        }

        Button(
            onClick = { if (!modelsReady && !isDownloadingModels) onDownloadModels() else onToggleRecord() },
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
                    .background(
                        color = if (state.isRecording) DriftColors.CanvasWhite else DriftColors.AcousticBlue,
                        shape = if (state.isRecording) RoundedCornerShape(2.dp) else CircleShape
                    )
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = when {
                    isDownloadingModels -> "DOWNLOADING MODELS..."
                    !modelsReady -> "DOWNLOAD MODELS"
                    state.isRecording -> "STOP RECORDING"
                    else -> "START CAPTURE"
                },
                fontSize = 13.sp,
                letterSpacing = 1.4.sp,
                fontWeight = FontWeight.SemiBold
            )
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
    val totalSec = ms / 1000
    val mins = totalSec / 60
    val secs = totalSec % 60
    return "%02d:%02d".format(mins, secs)
}
