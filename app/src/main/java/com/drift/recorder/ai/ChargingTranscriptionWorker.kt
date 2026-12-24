package com.drift.recorder.ai

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.drift.recorder.data.DriftDatabase
import com.drift.recorder.data.DriftSettingsStore
import com.drift.recorder.data.SegmentEntity
import com.drift.recorder.data.SyncStatus
import com.drift.recorder.data.TranscriptionStatus
import com.drift.recorder.security.CryptoAudioStore
import com.drift.recorder.sync.CloudSyncWorker
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * Background worker triggered automatically whenever the phone is plugged in
 * (via WorkManager charging constraint) or manually via "Transcribe Now".
 *
 * Safety guarantees:
 * - Single unique queue + process-wide Mutex prevents loading two Moonshine instances simultaneously.
 * - If unplugged/stopped mid-file, aborts cleanly without validating/deleting partial audio and resets
 *   status to PENDING_CHARGE for automatic retry on next charge.
 */
class ChargingTranscriptionWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = workerMutex.withLock {
        val db = DriftDatabase.get(applicationContext)
        val dao = db.dao()
        val cryptoStore = CryptoAudioStore(applicationContext)
        val settings = DriftSettingsStore(applicationContext).current
        val downloader = ModelDownloader(applicationContext)

        if (!downloader.areModelsReady()) {
            return@withLock Result.retry()
        }

        val pending = dao.getPendingTranscriptions()
        if (pending.isEmpty()) return@withLock Result.success()

        val engine = LocalSpeechEngine(downloader.modelsDir)
        var currentRecordingId: String? = null
        try {
            runCatching {
                setForeground(buildForegroundInfo("Preparing local transcription (${pending.size} queued)..."))
            }

            engine.initializeRecognition(enableSpeakerId = settings.speakerIdEnabled)

            pending.forEachIndexed { idx, rec ->
                if (isStopped) return@withLock Result.retry()

                if (!cryptoStore.hasAudioFile(rec.id)) {
                    dao.updateTranscriptionResult(
                        id = rec.id,
                        status = TranscriptionStatus.NEEDS_REVIEW,
                        summary = "Audio file missing before transcription",
                        audioDeleted = true,
                        audioBytesFreed = 0L,
                        syncStatus = SyncStatus.NOT_SYNCED
                    )
                    return@forEachIndexed
                }

                currentRecordingId = rec.id
                dao.updateStatus(rec.id, TranscriptionStatus.TRANSCRIBING)
                runCatching {
                    setForeground(
                        buildForegroundInfo("Transcribing ${idx + 1}/${pending.size}: ${rec.title}")
                    )
                }

                engine.resetSessionState()
                val timeline = cryptoStore.readTimelineIndex(rec.id)
                val (completedFully, produced) = transcribeEncryptedFile(
                    sessionId = rec.id,
                    createdAtMs = rec.createdAtMs,
                    timeline = timeline,
                    cryptoStore = cryptoStore,
                    engine = engine,
                    enableSpeakerId = settings.speakerIdEnabled
                )

                // CRITICAL: Never validate or delete audio if worker stopped (e.g. unplugged) mid-file
                if (!completedFully || isStopped) {
                    dao.updateStatus(rec.id, TranscriptionStatus.PENDING_CHARGE)
                    currentRecordingId = null
                    return@withLock Result.retry()
                }

                // Replace any partial segments from an interrupted prior run
                dao.deleteSegmentsForRecording(rec.id)
                if (produced.isNotEmpty()) {
                    dao.insertSegments(produced)
                }

                // Read back directly from SQLite to confirm persistence before validating
                val persisted = dao.getSegmentsOnce(rec.id)
                val effectiveSpeechMs = if (rec.speechDurationMs > 0L) rec.speechDurationMs else rec.durationMs
                val validation = TranscriptValidator.validate(persisted, effectiveSpeechMs)

                if (validation.isValid) {
                    val freedBytes = if (settings.autoDeleteAudioAfterValidation) {
                        cryptoStore.deleteRecording(rec.id)
                    } else {
                        0L
                    }
                    dao.updateTranscriptionResult(
                        id = rec.id,
                        status = TranscriptionStatus.VERIFIED,
                        summary = validation.summary,
                        audioDeleted = freedBytes > 0L,
                        audioBytesFreed = freedBytes,
                        syncStatus = SyncStatus.PENDING_SYNC
                    )
                } else {
                    // Validation failed -> preserve original encrypted audio for safety
                    dao.updateTranscriptionResult(
                        id = rec.id,
                        status = TranscriptionStatus.NEEDS_REVIEW,
                        summary = validation.summary,
                        audioDeleted = false,
                        audioBytesFreed = 0L,
                        syncStatus = SyncStatus.NOT_SYNCED
                    )
                }
                currentRecordingId = null
            }

            if (settings.cloudSyncEnabled && settings.cloudSyncWebhookUrl.isNotBlank()) {
                CloudSyncWorker.schedule(applicationContext, settings)
            }

            return@withLock Result.success()
        } catch (_: Exception) {
            currentRecordingId?.let { id ->
                runCatching { dao.updateStatus(id, TranscriptionStatus.PENDING_CHARGE) }
            }
            return@withLock Result.retry()
        } finally {
            engine.release()
        }
    }

    private suspend fun transcribeEncryptedFile(
        sessionId: String,
        createdAtMs: Long,
        timeline: List<Pair<Long, Long>>,
        cryptoStore: CryptoAudioStore,
        engine: LocalSpeechEngine,
        enableSpeakerId: Boolean
    ): Pair<Boolean, List<SegmentEntity>> {
        val chunkSamples = 512
        val byteBuf = ByteArray(chunkSamples * 2)
        val shortBuf = ShortArray(chunkSamples)
        val floatBuf = FloatArray(chunkSamples)
        val segments = mutableListOf<SegmentEntity>()

        var totalSamplesRead = 0L

        cryptoStore.openDecryptedInput(sessionId).use { input ->
            while (true) {
                if (isStopped) return false to emptyList()
                val bytesRead = readFully(input, byteBuf)
                if (bytesRead <= 0) break
                val samplesRead = bytesRead / 2
                if (samplesRead <= 0) break

                ByteBuffer.wrap(byteBuf, 0, samplesRead * 2)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .asShortBuffer()
                    .get(shortBuf, 0, samplesRead)

                for (i in 0 until samplesRead) {
                    floatBuf[i] = shortBuf[i] / 32768f
                }

                totalSamplesRead += samplesRead
                val audioOffsetMs = (totalSamplesRead * 1000L) / 16_000L
                val wallClockMs = resolveWallClock(audioOffsetMs, createdAtMs, timeline)
                val slice = if (samplesRead == chunkSamples) floatBuf else floatBuf.copyOf(samplesRead)

                val (_, utterances) = engine.acceptAudioForVad(slice, audioOffsetMs, wallClockMs)
                for (u in utterances) {
                    if (isStopped) return false to emptyList()
                    val chunk = engine.transcribeUtterance(u, enableSpeakerId) ?: continue
                    segments += SegmentEntity(
                        recordingId = sessionId,
                        timestampMs = chunk.timestampMs,
                        wallClockMs = chunk.wallClockMs,
                        speakerLabel = chunk.speakerLabel,
                        originalText = chunk.originalText
                    )
                }
            }
        }

        if (isStopped) return false to emptyList()
        val finalOffsetMs = (totalSamplesRead * 1000L) / 16_000L
        val finalWallMs = resolveWallClock(finalOffsetMs, createdAtMs, timeline)
        for (u in engine.flushVad(finalOffsetMs, finalWallMs)) {
            if (isStopped) return false to emptyList()
            val chunk = engine.transcribeUtterance(u, enableSpeakerId) ?: continue
            segments += SegmentEntity(
                recordingId = sessionId,
                timestampMs = chunk.timestampMs,
                wallClockMs = chunk.wallClockMs,
                speakerLabel = chunk.speakerLabel,
                originalText = chunk.originalText
            )
        }

        return true to segments
    }

    private fun resolveWallClock(
        audioOffsetMs: Long,
        createdAtMs: Long,
        timeline: List<Pair<Long, Long>>
    ): Long {
        if (timeline.isEmpty()) return createdAtMs + audioOffsetMs
        val entry = timeline.lastOrNull { it.first <= audioOffsetMs } ?: timeline.first()
        val delta = (audioOffsetMs - entry.first).coerceAtLeast(0L)
        return entry.second + delta
    }

    private fun readFully(input: java.io.InputStream, buffer: ByteArray): Int {
        var offset = 0
        while (offset < buffer.size) {
            val n = input.read(buffer, offset, buffer.size - offset)
            if (n < 0) break
            offset += n
        }
        return offset
    }

    private fun buildForegroundInfo(status: String): ForegroundInfo {
        val channelId = "drift_transcribe_channel"
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "Drift Charging Transcription", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = NotificationCompat.Builder(applicationContext, channelId)
            .setContentTitle("Drift Transcription")
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(102, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(102, notification)
        }
    }

    companion object {
        private const val WORK_QUEUE = "drift_transcribe_queue"
        private val workerMutex = Mutex()

        /**
         * Automatically invokes transcription in the background whenever the phone is plugged in.
         */
        fun scheduleWhenCharging(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiresCharging(true)
                .build()

            val request = OneTimeWorkRequestBuilder<ChargingTranscriptionWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .build()

            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_QUEUE,
                ExistingWorkPolicy.KEEP,
                request
            )
        }

        /** Runs pending transcription immediately (for testing or on-demand processing). */
        fun runNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<ChargingTranscriptionWorker>().build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_QUEUE,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
