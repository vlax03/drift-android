package com.drift.recorder.sync

import android.accounts.Account
import android.content.Context
import android.content.pm.PackageManager
import com.drift.recorder.data.DriftDatabase
import com.drift.recorder.data.InputValidator
import com.drift.recorder.data.SyncStatus
import com.drift.recorder.data.TranscriptionStatus
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { result ->
        if (cont.isActive) cont.resume(result)
    }
    addOnFailureListener { err ->
        if (cont.isActive) cont.resumeWithException(err)
    }
    addOnCanceledListener {
        if (cont.isActive) cont.cancel()
    }
}

data class DriveFolderItem(
    val id: String,
    val name: String,
    val isSharedDrive: Boolean = false
)

data class DriveAccountInfo(
    val email: String,
    val displayName: String
)

data class DriveSyncReport(
    val ok: Boolean,
    val uploadedCount: Int = 0,
    val message: String,
    val needsReauth: Boolean = false,
    val masterFileIds: DriveMasterFileIds = DriveMasterFileIds()
)

data class DriveAuthErrorInfo(
    val userMessage: String,
    val needsOAuthSetupHint: Boolean
)

/**
 * Lightweight, zero-SDK-bloat Google Drive REST API v3 client using Google Play Services
 * [Identity.getAuthorizationClient] for native Android account authorization and background
 * token acquisition.
 */
object GoogleDriveApiClient {

    /**
     * Non-sensitive, public-ready per-file Drive scope ($0, no CASA audit required for public apps):
     * lets each user connect their own Google Drive, create/browse project folders owned by Drift,
     * and sync files directly into their chosen folder without exposing unrelated private Drive files.
     */
    const val DRIVE_SCOPE = "https://www.googleapis.com/auth/drive.file"
    const val ROOT_FOLDER_ID = "root"
    const val ROOT_FOLDER_NAME = "My Drive"
    const val DEFAULT_PROJECT_FOLDER_NAME = "Drift"

    private const val FOLDER_MIME = "application/vnd.google-apps.folder"
    private const val API_BASE = "https://www.googleapis.com/drive/v3"
    private const val UPLOAD_BASE = "https://www.googleapis.com/upload/drive/v3"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000

    fun buildAuthRequest(accountEmail: String?): AuthorizationRequest {
        val builder = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(DRIVE_SCOPE)))
        if (!accountEmail.isNullOrBlank()) {
            builder.setAccount(Account(accountEmail.trim(), "com.google"))
        }
        return builder.build()
    }

    /**
     * Attempts to acquire a fresh OAuth access token silently (safe for background workers).
     * Returns `null` if Google requires interactive user consent/re-authentication.
     */
    suspend fun getSilentAccessToken(context: Context, accountEmail: String): String? {
        if (accountEmail.isBlank()) return null
        return runCatching {
            val result = Identity.getAuthorizationClient(context)
                .authorize(buildAuthRequest(accountEmail))
                .awaitTask()
            if (result.hasResolution()) {
                null
            } else if (!hasRequiredDriveScope(result.grantedScopes)) {
                null
            } else {
                result.accessToken?.takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }

    /**
     * Checks that the granted scopes returned by Google Play Services include [DRIVE_SCOPE]
     * (handles Google's granular consent screen where a user can tap Continue without ticking
     * the Drive checkbox). Empty lists are tolerated for older Play Services responses that omit
     * the grantedScopes extra when a valid access token is returned.
     */
    internal fun hasRequiredDriveScope(grantedScopes: List<String>?): Boolean {
        if (grantedScopes.isNullOrEmpty()) return true
        return grantedScopes.any { it.equals(DRIVE_SCOPE, ignoreCase = true) }
    }

    /**
     * Classifies a Play Services `AuthorizationClient` failure so unregistered/mismatched
     * Android OAuth clients (`8: UNREGISTERED_ON_API_CONSOLE`, `10: DEVELOPER_ERROR`,
     * `16: Account reauth failed`, or sub-1.5s auto-dismissed resolutions) surface actionable
     * OAuth setup diagnostics instead of a misleading user-denial message.
     */
    internal fun classifyAuthError(
        statusCode: Int?,
        rawMessage: String?,
        elapsedMs: Long? = null
    ): DriveAuthErrorInfo {
        val msg = rawMessage.orEmpty().trim()
        val isInstantAutoDismiss = elapsedMs != null && elapsedMs in 0L..1_500L
        val mentionsReauthOrConfig = msg.contains("DEVELOPER_ERROR", ignoreCase = true) ||
            msg.contains("UNREGISTERED_ON_API_CONSOLE", ignoreCase = true) ||
            msg.contains("Account reauth failed", ignoreCase = true) ||
            msg.contains("reauth", ignoreCase = true) ||
            msg.contains("not configured", ignoreCase = true) ||
            msg.contains("not registered", ignoreCase = true) ||
            msg.contains("10:")

        val isConfigError = statusCode == 10 ||
            statusCode == 8 ||
            mentionsReauthOrConfig ||
            (statusCode == 16 && isInstantAutoDismiss)

        return when {
            isConfigError -> {
                val detail = buildString {
                    if (statusCode != null) append("code $statusCode")
                    if (msg.isNotBlank()) {
                        if (isNotEmpty()) append(" — ")
                        append(msg)
                    }
                }
                DriveAuthErrorInfo(
                    userMessage = "Google Drive OAuth setup required for this APK" +
                        (if (detail.isNotBlank()) " ($detail)" else "") +
                        ". Verify the Android OAuth client SHA-1, Google Drive API, and OAuth Audience/Test Users below.",
                    needsOAuthSetupHint = true
                )
            }

            statusCode == 16 -> DriveAuthErrorInfo(
                userMessage = "Google Drive permission was not granted (cancelled).",
                needsOAuthSetupHint = false
            )

            statusCode == 7 -> DriveAuthErrorInfo(
                userMessage = "Google Drive network error (code 7) — check internet connection and retry.",
                needsOAuthSetupHint = false
            )

            statusCode == 4 || statusCode == 5 -> DriveAuthErrorInfo(
                userMessage = "Google account needs sign-in (code $statusCode) — check your Google account in Android Settings.",
                needsOAuthSetupHint = false
            )

            else -> DriveAuthErrorInfo(
                userMessage = "Google Drive error${if (statusCode != null) " ($statusCode)" else ""}: ${msg.ifBlank { "check internet connection" }}",
                needsOAuthSetupHint = false
            )
        }
    }

    /**
     * Classifies an `Activity.RESULT_CANCELED` callback from Play Services when `result.data` is
     * completely null. Sub-1.5s dismissals indicate Play Services rejected the app before showing
     * a consent dialog (typically missing/mismatched Android OAuth client SHA-1 or unapproved
     * account on a Testing consent screen).
     */
    internal fun classifyCancelledResolutionWithoutData(elapsedMs: Long?): DriveAuthErrorInfo {
        val isInstantAutoDismiss = elapsedMs != null && elapsedMs in 0L..1_500L
        return if (isInstantAutoDismiss) {
            DriveAuthErrorInfo(
                userMessage = "Google Play Services closed authorization immediately without showing consent. " +
                    "Verify the Android OAuth client package & SHA-1, Google Drive API, and OAuth Audience/Test Users below.",
                needsOAuthSetupHint = true
            )
        } else {
            DriveAuthErrorInfo(
                userMessage = "Google Drive permission was not granted. If no Google consent prompt appeared, tap OAuth Setup below to check this APK's SHA-1.",
                needsOAuthSetupHint = false
            )
        }
    }

    /**
     * Reads the running APK's signing certificate SHA-1 fingerprint (AA:BB:CC:...) so publishers
     * registering the free Google Cloud Android OAuth Client can copy it in one tap.
     */
    @Suppress("DEPRECATION")
    fun getAppSigningSha1(context: Context): String = runCatching {
        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_SIGNING_CERTIFICATES
        )
        val sig = pkgInfo.signingInfo?.apkContentsSigners?.firstOrNull()
            ?: pkgInfo.signingInfo?.signingCertificateHistory?.firstOrNull()
            ?: return@runCatching "Unavailable"
        val digest = MessageDigest.getInstance("SHA-1").digest(sig.toByteArray())
        digest.joinToString(":") { "%02X".format(it) }
    }.getOrDefault("Unavailable")

    suspend fun fetchAccountInfo(accessToken: String): DriveAccountInfo = withContext(Dispatchers.IO) {
        val url = "$API_BASE/about?fields=user(emailAddress,displayName)"
        val resp = executeJsonGet(url, accessToken)
        val user = resp.optJSONObject("user") ?: JSONObject()
        DriveAccountInfo(
            email = user.optString("emailAddress", ""),
            displayName = user.optString("displayName", "")
        )
    }

    /**
     * Lists non-trashed Drift project folders inside [parentId]. With `drive.file` scope, Google
     * returns folders created by Drift (even if the user later moved them in Google Drive).
     */
    suspend fun listFolders(
        accessToken: String,
        parentId: String = ROOT_FOLDER_ID
    ): List<DriveFolderItem> = withContext(Dispatchers.IO) {
        val escapedParent = escapeDriveQueryLiteral(parentId)
        val query = "'$escapedParent' in parents and mimeType = '$FOLDER_MIME' and trashed = false"
        val encodedQ = URLEncoder.encode(query, "UTF-8")
        val url = "$API_BASE/files?q=$encodedQ&fields=files(id,name)&orderBy=name&pageSize=100" +
            "&supportsAllDrives=true&includeItemsFromAllDrives=true"

        val resp = executeJsonGet(url, accessToken)
        val filesArr = resp.optJSONArray("files") ?: JSONArray()
        val folders = ArrayList<DriveFolderItem>(filesArr.length())
        for (i in 0 until filesArr.length()) {
            val obj = filesArr.optJSONObject(i) ?: continue
            val id = obj.optString("id", "")
            val name = obj.optString("name", "")
            if (id.isNotBlank() && name.isNotBlank()) {
                folders += DriveFolderItem(id = id, name = name, isSharedDrive = false)
            }
        }
        folders
    }

    suspend fun createFolder(
        accessToken: String,
        name: String,
        parentId: String = ROOT_FOLDER_ID
    ): DriveFolderItem = withContext(Dispatchers.IO) {
        val cleanName = name.trim().ifBlank { "Drift Recordings" }
        val meta = JSONObject().apply {
            put("name", cleanName)
            put("mimeType", FOLDER_MIME)
            put("parents", JSONArray().put(parentId))
        }
        val url = "$API_BASE/files?fields=id,name&supportsAllDrives=true"
        val conn = openConnection(url, "POST", accessToken)
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        conn.doOutput = true
        conn.outputStream.use { it.write(meta.toString().toByteArray(Charsets.UTF_8)) }

        val json = readJsonResponse(conn)
        DriveFolderItem(
            id = json.getString("id"),
            name = json.optString("name", cleanName)
        )
    }

    /**
     * Finds a file by exact name inside [folderId] and updates it in place, or creates it if new.
     * Prevents duplicate files on repeated syncs.
     */
    suspend fun upsertFile(
        accessToken: String,
        folderId: String,
        fileName: String,
        mimeType: String,
        contentBytes: ByteArray
    ): String = withContext(Dispatchers.IO) {
        val existingId = findFileIdInFolder(accessToken, folderId, fileName)
        val boundary = "drift_multipart_${System.currentTimeMillis()}"
        val metadata = JSONObject().apply {
            put("name", fileName)
            if (existingId == null) {
                put("parents", JSONArray().put(folderId))
            }
        }
        val body = buildMultipartBody(
            metadataJson = metadata.toString(),
            mimeType = mimeType,
            contentBytes = contentBytes,
            boundary = boundary
        )

        val (url, method, overridePatch) = if (existingId != null) {
            Triple(
                "$UPLOAD_BASE/files/$existingId?uploadType=multipart&fields=id&supportsAllDrives=true",
                "POST",
                true
            )
        } else {
            Triple(
                "$UPLOAD_BASE/files?uploadType=multipart&fields=id&supportsAllDrives=true",
                "POST",
                false
            )
        }

        val conn = openConnection(url, method, accessToken)
        if (overridePatch) {
            conn.setRequestProperty("X-HTTP-Method-Override", "PATCH")
        }
        conn.setRequestProperty("Content-Type", "multipart/related; boundary=$boundary")
        conn.doOutput = true
        conn.outputStream.use { it.write(body) }

        val json = readJsonResponse(conn)
        json.optString("id", existingId ?: "")
    }

    /**
     * Syncs Drift's master tables (`Drift_Meetings.csv`, `Drift_Action_Items.csv`,
     * `Drift_Field_Report.txt`), each transcribed recording's structured `.txt` and rich `.csv`,
     * and the auto-updated AI handoff guide (`00_DRIFT_AI_INSTRUCTIONS.md`, built in memory and
     * never stored on local device storage) directly into the user's selected Google Drive folder.
     */
    suspend fun syncAllToDriveFolder(
        context: Context,
        accessToken: String,
        folderId: String,
        folderPath: String,
        accountEmail: String = "",
        forceFullSync: Boolean = false
    ): DriveSyncReport = withContext(Dispatchers.IO) {
        if (folderId.isBlank()) {
            return@withContext DriveSyncReport(
                ok = false,
                message = "Choose a Google Drive folder first"
            )
        }
        runCatching {
            val dao = DriftDatabase.get(context).dao()
            val recs = dao.getAllRecordingsOnce()
            val sumsById = dao.getAllSummariesOnce().associateBy { it.recordingId }
            val allActs = dao.getAllActionItemsOnce()
            val actsByRec = allActs.groupBy { it.recordingId }
            val segsByRec = dao.getAllSegmentsOnce().groupBy { it.recordingId }

            var uploaded = 0

            // 1. Master Google Sheets-ready CSVs + combined structured field dossier
            val meetingsCsv = TranscriptExporter.formatMeetingsSummaryCsv(recs, sumsById, actsByRec)
            val meetingsFileId = upsertFile(
                accessToken = accessToken,
                folderId = folderId,
                fileName = "Drift_Meetings.csv",
                mimeType = "text/csv",
                contentBytes = meetingsCsv.toByteArray(Charsets.UTF_8)
            )
            uploaded++

            val actionsCsv = TranscriptExporter.formatActionItemsCsv(recs.associateBy { it.id }, allActs)
            val actionsFileId = upsertFile(
                accessToken = accessToken,
                folderId = folderId,
                fileName = "Drift_Action_Items.csv",
                mimeType = "text/csv",
                contentBytes = actionsCsv.toByteArray(Charsets.UTF_8)
            )
            uploaded++

            val masterTxt = TranscriptExporter.formatBatchStructuredTxt(recs, sumsById, actsByRec, segsByRec)
            val reportFileId = upsertFile(
                accessToken = accessToken,
                folderId = folderId,
                fileName = "Drift_Field_Report.txt",
                mimeType = "text/plain",
                contentBytes = masterTxt.toByteArray(Charsets.UTF_8)
            )
            uploaded++

            // 2. Per-meeting structured .txt & rich .csv files in the chosen Drive location
            // Incremental syncs only upload meetings not yet marked SYNCED; manual syncs upload all.
            val syncStartMs = System.currentTimeMillis()
            val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            var skippedSynced = 0
            for (rec in recs) {
                val segs = segsByRec[rec.id].orEmpty()
                if (segs.isEmpty() || !isRecordingReadyForDriveUpload(rec.transcriptionStatus)) continue
                if (!shouldUploadMeetingFiles(rec.syncStatus, forceFullSync)) {
                    skippedSynced++
                    continue
                }
                val sum = sumsById[rec.id]
                val acts = actsByRec[rec.id].orEmpty()
                val baseName = buildMeetingFileBaseName(dateFmt.format(Date(rec.createdAtMs)), rec.title)

                val singleTxt = TranscriptExporter.formatStructuredTxt(rec, segs, sum, acts)
                upsertFile(
                    accessToken = accessToken,
                    folderId = folderId,
                    fileName = "$baseName.txt",
                    mimeType = "text/plain",
                    contentBytes = singleTxt.toByteArray(Charsets.UTF_8)
                )
                uploaded++

                val singleCsv = if (sum != null || acts.isNotEmpty()) {
                    TranscriptExporter.formatRichMeetingCsv(rec, segs, sum, acts)
                } else {
                    TranscriptExporter.formatAsCsv(rec, segs)
                }
                upsertFile(
                    accessToken = accessToken,
                    folderId = folderId,
                    fileName = "$baseName.csv",
                    mimeType = "text/csv",
                    contentBytes = singleCsv.toByteArray(Charsets.UTF_8)
                )
                uploaded++

                dao.updateSyncStatus(rec.id, SyncStatus.SYNCED, syncStartMs)
            }

            // 3. In-memory AI handoff manual (00_DRIFT_AI_INSTRUCTIONS.md) uploaded straight to Drive
            val preGuideIds = DriveMasterFileIds(
                meetingsCsvId = meetingsFileId,
                actionItemsCsvId = actionsFileId,
                fieldReportTxtId = reportFileId
            )
            val guideMarkdown = AiHandoffGuideGenerator.generate(
                AiHandoffContext(
                    accountEmail = accountEmail,
                    folderId = folderId,
                    folderPath = folderPath,
                    masterFileIds = preGuideIds,
                    recordings = recs,
                    summariesById = sumsById,
                    actionsByRecordingId = actsByRec,
                    segmentsByRecordingId = segsByRec
                )
            )
            val guideFileId = upsertFile(
                accessToken = accessToken,
                folderId = folderId,
                fileName = AiHandoffGuideGenerator.FILE_NAME,
                mimeType = AiHandoffGuideGenerator.MIME_TYPE,
                contentBytes = guideMarkdown.toByteArray(Charsets.UTF_8)
            )
            uploaded++

            com.drift.recorder.data.DriftLog.i(
                "DriveSync",
                "Synced recs=${recs.size} uploadedFiles=$uploaded skippedSynced=$skippedSynced forceFull=$forceFullSync elapsedMs=${System.currentTimeMillis() - syncStartMs}"
            )

            val label = folderPath.ifBlank { ROOT_FOLDER_NAME }
            val summaryMsg = if (recs.isEmpty()) {
                "Synced AI Setup Guide & starter files to $label"
            } else {
                "Synced ${recs.size} meeting${if (recs.size == 1) "" else "s"} + AI Setup Guide to $label"
            }
            DriveSyncReport(
                ok = true,
                uploadedCount = uploaded,
                message = summaryMsg,
                masterFileIds = preGuideIds.copy(guideFileId = guideFileId)
            )
        }.getOrElse { err ->
            com.drift.recorder.data.DriftLog.w("DriveSync", "Drive sync failed", err)
            val msg = err.message ?: "Google Drive sync failed"
            val isAuth = msg.contains("401") || msg.contains("UNAUTHENTICATED", ignoreCase = true)
            DriveSyncReport(
                ok = false,
                message = if (isAuth) "Google sign-in expired — tap Connect to sign in again" else msg,
                needsReauth = isAuth
            )
        }
    }

    internal fun shouldUploadMeetingFiles(syncStatus: String, forceFullSync: Boolean): Boolean =
        forceFullSync || syncStatus != SyncStatus.SYNCED

    private fun findFileIdInFolder(
        accessToken: String,
        folderId: String,
        fileName: String
    ): String? {
        val escapedFolder = escapeDriveQueryLiteral(folderId)
        val escapedName = escapeDriveQueryLiteral(fileName)
        val query = "'$escapedFolder' in parents and name = '$escapedName' and trashed = false"
        val encodedQ = URLEncoder.encode(query, "UTF-8")
        val url = "$API_BASE/files?q=$encodedQ&fields=files(id)&pageSize=1" +
            "&supportsAllDrives=true&includeItemsFromAllDrives=true"
        val json = executeJsonGet(url, accessToken)
        val arr = json.optJSONArray("files") ?: return null
        if (arr.length() == 0) return null
        return arr.optJSONObject(0)?.optString("id")?.takeIf { it.isNotBlank() }
    }

    private fun executeJsonGet(url: String, accessToken: String): JSONObject {
        val conn = openConnection(url, "GET", accessToken)
        return readJsonResponse(conn)
    }

    private fun openConnection(url: String, method: String, accessToken: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Accept", "application/json")
        }

    private fun readJsonResponse(conn: HttpURLConnection): JSONObject {
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val apiMsg = runCatching {
                    JSONObject(text).optJSONObject("error")?.optString("message").orEmpty()
                }.getOrDefault("")
                throw IllegalStateException("Drive HTTP $code${if (apiMsg.isNotBlank()) ": $apiMsg" else ""}")
            }
            if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    internal fun escapeDriveQueryLiteral(value: String): String =
        value.replace("\\", "\\\\").replace("'", "\\'")

    internal fun isRecordingReadyForDriveUpload(transcriptionStatus: String): Boolean =
        transcriptionStatus == TranscriptionStatus.VERIFIED

    internal fun buildMeetingFileBaseName(dateSlug: String, title: String): String {
        val safeTitle = InputValidator.safeExportFilename(title).take(48)
        return "${dateSlug}_$safeTitle"
    }

    internal fun buildMultipartBody(
        metadataJson: String,
        mimeType: String,
        contentBytes: ByteArray,
        boundary: String
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val crlf = "\r\n"
        out.write("--$boundary$crlf".toByteArray(Charsets.UTF_8))
        out.write("Content-Type: application/json; charset=UTF-8$crlf$crlf".toByteArray(Charsets.UTF_8))
        out.write(metadataJson.toByteArray(Charsets.UTF_8))
        out.write(crlf.toByteArray(Charsets.UTF_8))
        out.write("--$boundary$crlf".toByteArray(Charsets.UTF_8))
        out.write("Content-Type: $mimeType$crlf$crlf".toByteArray(Charsets.UTF_8))
        out.write(contentBytes)
        out.write("$crlf--$boundary--$crlf".toByteArray(Charsets.UTF_8))
        return out.toByteArray()
    }
}
