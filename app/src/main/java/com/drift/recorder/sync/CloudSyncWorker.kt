package com.drift.recorder.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.drift.recorder.ai.AiPipelineGate
import com.drift.recorder.ai.LocalMeetingSummarizer
import com.drift.recorder.ai.ModelManager
import com.drift.recorder.data.ActionItemEntity
import com.drift.recorder.data.DriftDatabase
import com.drift.recorder.data.DriftLog
import com.drift.recorder.data.DriftSettings
import com.drift.recorder.data.DriftSettingsStore
import com.drift.recorder.data.InputValidator
import com.drift.recorder.data.MeetingSummaryEntity
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.data.SegmentEntity
import com.drift.recorder.data.SyncStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class WebhookTestResult(
    val ok: Boolean,
    val message: String
)

/**
 * Syncs verified local transcripts, local summaries, decisions, and action items to
 * Google Workspace (Google Sheets + Google Drive Docs via a free Google Apps Script Web App).
 *
 * Strictly obeys the user's power and network rules via WorkManager Constraints:
 * - Power: `syncRequireCharging = true` -> plugged in + internet; `false` -> battery + internet
 * - Network: `syncWifiOnly = true` -> Wi-Fi (UNMETERED) only; `false` -> Wi-Fi or Cellular (CONNECTED)
 */
class CloudSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = syncMutex.withLock {
        if (AiPipelineGate.shouldDeferBackgroundSync(ModelManager.get(applicationContext).isBusy)) {
            DriftLog.i("CloudSync", "Deferring Cloud sync until active transcription/summarization completes")
            return@withLock Result.retry()
        }
        val settings = DriftSettingsStore.get(applicationContext).current
        if (!settings.cloudSyncEnabled || !isValidWebhookUrl(settings.cloudSyncWebhookUrl)) {
            return@withLock Result.success()
        }

        val dao = DriftDatabase.get(applicationContext).dao()
        val pending = dao.getPendingCloudSyncs()
        if (pending.isEmpty()) return@withLock Result.success()

        var anyFailed = false
        for (rec in pending) {
            if (isStopped) return@withLock Result.retry()
            val segments = dao.getSegmentsOnce(rec.id)
            val summary = dao.getSummaryOnce(rec.id)
            val actionItems = dao.getActionItemsOnce(rec.id)
            val payload = buildSyncPayload(
                recording = rec,
                segments = segments,
                secret = settings.cloudSyncSecret,
                summary = summary,
                actionItems = actionItems
            )

            val (ok, _) = postJson(settings.cloudSyncWebhookUrl.trim(), payload.toString())
            if (ok) {
                dao.updateSyncStatus(rec.id, SyncStatus.SYNCED, System.currentTimeMillis())
            } else {
                dao.updateSyncStatus(rec.id, SyncStatus.SYNC_FAILED, null)
                anyFailed = true
            }
        }

        return@withLock if (anyFailed) Result.retry() else Result.success()
    }

    companion object {
        private const val WORK_SYNC = "drift_cloud_sync_queue"
        private val syncMutex = Mutex()

        fun isValidWebhookUrl(url: String): Boolean =
            InputValidator.isValidHttpsWebhookUrl(url)

        /**
         * Rejects Apps Script / webhook responses that explicitly return `{"ok": false}`
         * (e.g., wrong shared secret) even when the HTTP status code is 200.
         */
        internal fun isResponseAccepted(body: String): Boolean {
            val trimmed = body.trim()
            if (trimmed.isEmpty() || !trimmed.startsWith("{")) return true
            val rejected = Regex("\"ok\"\\s*:\\s*false", RegexOption.IGNORE_CASE)
            return !rejected.containsMatchIn(trimmed)
        }

        private fun readBodySafely(conn: HttpURLConnection): String = runCatching {
            conn.inputStream.bufferedReader().use { it.readText() }
        }.getOrDefault("")

        internal fun postJson(endpointUrl: String, jsonBody: String): Pair<Boolean, String> = runCatching {
            if (!isValidWebhookUrl(endpointUrl)) return@runCatching false to "Invalid HTTPS URL"
            val conn = (URL(endpointUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                instanceFollowRedirects = false // Handle Google Apps Script 302 redirect cleanly
                connectTimeout = 15_000
                readTimeout = 30_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("User-Agent", "Drift-Android")
            }

            try {
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                when (code) {
                    in 200..299 -> {
                        val body = readBodySafely(conn)
                        isResponseAccepted(body) to body
                    }
                    301, 302, 303, 307, 308 -> {
                        val location = conn.getHeaderField("Location") ?: return@runCatching true to ""
                        if (!isValidWebhookUrl(location)) return@runCatching false to "Blocked redirect"
                        val follow = (URL(location).openConnection() as HttpURLConnection).apply {
                            requestMethod = "GET"
                            connectTimeout = 15_000
                            readTimeout = 20_000
                        }
                        try {
                            val followBody = readBodySafely(follow)
                            val accepted = follow.responseCode in 200..299 && isResponseAccepted(followBody)
                            accepted to followBody
                        } finally {
                            follow.disconnect()
                        }
                    }
                    else -> false to "HTTP $code"
                }
            } finally {
                conn.disconnect()
            }
        }.getOrElse { err ->
            false to (err.message ?: "Network error")
        }

        /**
         * Verifies the user's Google Apps Script Web App URL + secret from Settings with a
         * lightweight ping payload so setup problems are caught immediately.
         */
        suspend fun testConnection(endpointUrl: String, secret: String): WebhookTestResult =
            withContext(Dispatchers.IO) {
                val trimmed = endpointUrl.trim()
                if (!isValidWebhookUrl(trimmed)) {
                    return@withContext WebhookTestResult(false, "Enter a valid https:// Apps Script URL")
                }
                val ping = JSONObject().apply {
                    put("action", "ping")
                    if (secret.isNotBlank()) put("secret", secret.trim())
                }
                val (ok, body) = postJson(trimmed, ping.toString())
                if (ok) {
                    val sheetName = runCatching {
                        JSONObject(body).optString("spreadsheetName", "")
                    }.getOrDefault("")
                    val label = if (sheetName.isNotBlank()) {
                        "Connected to \"$sheetName\""
                    } else {
                        "Connected to Google Workspace"
                    }
                    WebhookTestResult(true, label)
                } else {
                    val reason = runCatching {
                        JSONObject(body).optString("error", "")
                    }.getOrDefault("").ifBlank { body.take(80).ifBlank { "Check URL & deployment access" } }
                    WebhookTestResult(false, "Failed: $reason")
                }
            }

        fun buildConstraints(settings: DriftSettings): Constraints =
            Constraints.Builder()
                .setRequiredNetworkType(
                    if (settings.syncWifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
                )
                .setRequiresCharging(settings.syncRequireCharging)
                .build()

        fun buildSyncPayload(
            recording: RecordingEntity,
            segments: List<SegmentEntity>,
            secret: String,
            summary: MeetingSummaryEntity? = null,
            actionItems: List<ActionItemEntity> = emptyList()
        ): JSONObject {
            val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
            val createdDate = Date(recording.createdAtMs)

            val segArray = JSONArray()
            val transcriptLines = StringBuilder()
            val speakers = linkedSetOf<String>()

            segments.forEach { seg ->
                speakers += seg.speakerLabel
                val wallMs = if (seg.wallClockMs > 0L) seg.wallClockMs else (recording.createdAtMs + seg.timestampMs)
                val segTime = timeFmt.format(Date(wallMs))
                transcriptLines.append("[").append(segTime).append("] ")
                    .append(seg.speakerLabel).append(": ")
                    .append(seg.originalText).append("\n")

                segArray.put(
                    JSONObject().apply {
                        put("timestampMs", seg.timestampMs)
                        put("wallClockTime", segTime)
                        put("speaker", seg.speakerLabel)
                        put("text", seg.originalText)
                    }
                )
            }

            val keyPointsArray = JSONArray()
            LocalMeetingSummarizer.parseStringList(summary?.keyPointsJson).forEach { keyPointsArray.put(it) }

            val decisionsArray = JSONArray()
            LocalMeetingSummarizer.parseStringList(summary?.decisionsJson).forEach { decisionsArray.put(it) }

            val actionsArray = JSONArray()
            actionItems.forEach { item ->
                actionsArray.put(
                    JSONObject().apply {
                        put("owner", item.owner)
                        put("task", item.task)
                        put("deadline", item.deadline)
                        put("deadlineIso", item.deadlineIso ?: "")
                        put("completed", item.completed)
                        put("sourceTimestampMs", item.sourceTimestampMs)
                    }
                )
            }

            val participantsStr = summary?.participantsCsv?.takeIf { it.isNotBlank() }
                ?: speakers.joinToString(", ")

            return JSONObject().apply {
                if (secret.isNotBlank()) put("secret", secret)
                put("recordingId", recording.id)
                put("title", recording.title)
                put("tag", recording.tagLabel ?: "")
                put("date", dateFmt.format(createdDate))
                put("time", timeFmt.format(createdDate))
                put("createdAtMs", recording.createdAtMs)
                put("durationSec", recording.durationMs / 1000L)
                put("speechDurationSec", recording.speechDurationMs / 1000L)
                put("inputSource", recording.inputSource)
                put("speakerCount", speakers.size)
                put("speakers", speakers.joinToString(", "))
                put("participants", participantsStr)
                put("validationSummary", recording.validationSummary ?: "")
                put("summaryOverview", summary?.overview ?: "")
                put("summaryEngine", summary?.engineLabel ?: "")
                put("keyPoints", keyPointsArray)
                put("decisions", decisionsArray)
                put("actionItems", actionsArray)
                put("transcript", transcriptLines.toString().trim())
                put("segments", segArray)
            }
        }

        /**
         * Enqueues or updates the background Google Workspace / Sheets sync worker
         * using the user's current charging + Wi-Fi/cellular settings.
         */
        fun schedule(context: Context, settings: DriftSettings = DriftSettingsStore.get(context).current) {
            val wm = WorkManager.getInstance(context.applicationContext)
            if (!settings.cloudSyncEnabled || !isValidWebhookUrl(settings.cloudSyncWebhookUrl)) {
                wm.cancelUniqueWork(WORK_SYNC)
                return
            }

            val request = OneTimeWorkRequestBuilder<CloudSyncWorker>()
                .setConstraints(buildConstraints(settings))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .build()

            wm.enqueueUniqueWork(
                WORK_SYNC,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }

        /**
         * Triggers an immediate sync obeying only the user's Wi-Fi vs Cellular toggle
         * (ignores charging requirement since the user explicitly tapped "Sync Now").
         */
        fun syncNow(context: Context, settings: DriftSettings = DriftSettingsStore.get(context).current) {
            if (!settings.cloudSyncEnabled || !isValidWebhookUrl(settings.cloudSyncWebhookUrl)) return
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(
                    if (settings.syncWifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
                )
                .build()

            val request = OneTimeWorkRequestBuilder<CloudSyncWorker>()
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_SYNC,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
