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
import com.drift.recorder.data.DriftDatabase
import com.drift.recorder.data.DriftSettings
import com.drift.recorder.data.DriftSettingsStore
import com.drift.recorder.data.InputValidator
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.data.SegmentEntity
import com.drift.recorder.data.SyncStatus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Syncs verified local transcripts to Google Workspace / Google Sheets (via a Google Apps Script
 * Web App endpoint or custom webhook).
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
        val settings = DriftSettingsStore(applicationContext).current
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
            val payload = buildSyncPayload(rec, segments, settings.cloudSyncSecret)

            val ok = postJson(settings.cloudSyncWebhookUrl.trim(), payload.toString())
            if (ok) {
                dao.updateSyncStatus(rec.id, SyncStatus.SYNCED, System.currentTimeMillis())
            } else {
                dao.updateSyncStatus(rec.id, SyncStatus.SYNC_FAILED, null)
                anyFailed = true
            }
        }

        return@withLock if (anyFailed) Result.retry() else Result.success()
    }

    private fun postJson(endpointUrl: String, jsonBody: String): Boolean = runCatching {
        if (!isValidWebhookUrl(endpointUrl)) return@runCatching false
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
                in 200..299 -> isResponseAccepted(readBodySafely(conn))
                301, 302, 303, 307, 308 -> {
                    // Google Apps Script Web Apps return 302 after executing doPost(e);
                    // only follow HTTPS redirects to inspect {"ok":true/false}.
                    val location = conn.getHeaderField("Location") ?: return@runCatching true
                    if (!isValidWebhookUrl(location)) return@runCatching false
                    val follow = (URL(location).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 15_000
                        readTimeout = 20_000
                    }
                    try {
                        follow.responseCode in 200..299 && isResponseAccepted(readBodySafely(follow))
                    } finally {
                        follow.disconnect()
                    }
                }
                else -> false
            }
        } finally {
            conn.disconnect()
        }
    }.getOrDefault(false)

    private fun readBodySafely(conn: HttpURLConnection): String = runCatching {
        conn.inputStream.bufferedReader().use { it.readText() }
    }.getOrDefault("")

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
            secret: String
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
                put("validationSummary", recording.validationSummary ?: "")
                put("transcript", transcriptLines.toString().trim())
                put("segments", segArray)
            }
        }

        /**
         * Enqueues or updates the background Google Workspace / Sheets sync worker
         * using the user's current charging + Wi-Fi/cellular settings.
         */
        fun schedule(context: Context, settings: DriftSettings = DriftSettingsStore(context).current) {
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
        fun syncNow(context: Context, settings: DriftSettings = DriftSettingsStore(context).current) {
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
