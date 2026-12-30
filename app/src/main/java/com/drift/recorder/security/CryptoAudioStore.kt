package com.drift.recorder.security

import android.content.Context
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import com.google.crypto.tink.streamingaead.StreamingAeadConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.file.StandardOpenOption

data class TranscriptionCheckpoint(
    val completedSamples: Long,
    val speakerCentroids: List<Pair<Int, FloatArray>>,
    val speakerCounts: List<Int>
)

class CryptoAudioStore(context: Context) {

    private val appContext = context.applicationContext
    private val recordingsDir = File(appContext.filesDir, "drift_vault").apply { mkdirs() }
    private val streamingAead: StreamingAead

    init {
        StreamingAeadConfig.register()
        val keysetHandle = AndroidKeysetManager.Builder()
            .withSharedPref(appContext, "drift_keyset", "drift_keyset_prefs")
            .withKeyTemplate(KeyTemplates.get("AES256_GCM_HKDF_4KB"))
            .withMasterKeyUri("android-keystore://drift_master_audio_key")
            .build()
            .keysetHandle

        streamingAead = keysetHandle.getPrimitive(StreamingAead::class.java)
    }

    private fun audioFile(sessionId: String) = File(recordingsDir, "$sessionId.pcm.enc")
    private fun indexFile(sessionId: String) = File(recordingsDir, "$sessionId.idx")
    private fun checkpointFile(sessionId: String) = File(recordingsDir, "$sessionId.ckpt")

    fun openEncryptedOutput(sessionId: String): Pair<File, OutputStream> {
        val file = audioFile(sessionId)
        val rawOut = FileOutputStream(file)
        // Session ID bound as Associated Data (AAD) prevents file-swapping attacks
        val encryptedOut = streamingAead.newEncryptingStream(rawOut, sessionId.toByteArray(Charsets.UTF_8))
        return file to encryptedOut
    }

    fun openDecryptedInput(sessionId: String): InputStream {
        val file = audioFile(sessionId)
        return streamingAead.newDecryptingStream(FileInputStream(file), sessionId.toByteArray(Charsets.UTF_8))
    }

    fun openSeekableDecryptedChannel(sessionId: String): SeekableByteChannel {
        val file = audioFile(sessionId)
        val fileChannel = FileChannel.open(file.toPath(), StandardOpenOption.READ)
        return streamingAead.newSeekableDecryptingChannel(fileChannel, sessionId.toByteArray(Charsets.UTF_8))
    }

    fun hasAudioFile(sessionId: String): Boolean {
        val f = audioFile(sessionId)
        return f.exists() && f.length() > 0L
    }

    fun getAudioFileSize(sessionId: String): Long =
        audioFile(sessionId).takeIf { it.exists() }?.length() ?: 0L

    /**
     * Returns the exact decrypted PCM byte size using Tink's seekable channel header (O(1)),
     * falling back to an estimate from ciphertext size if unavailable.
     */
    fun getDecryptedPcmByteSize(sessionId: String): Long {
        if (!hasAudioFile(sessionId)) return 0L
        return runCatching {
            openSeekableDecryptedChannel(sessionId).use { it.size() }
        }.getOrElse {
            // AES256_GCM_HKDF_4KB adds 16-byte tag per 4KB segment (~0.4% overhead)
            (getAudioFileSize(sessionId) - 40L).coerceAtLeast(0L)
        }
    }

    /**
     * Saves burst timeline mapping (audioOffsetMs,wallClockMs) for speech-trimmed recordings
     * so offline transcription restores exact real-world timestamps.
     */
    fun writeTimelineIndex(sessionId: String, entries: List<Pair<Long, Long>>) {
        if (entries.isEmpty()) return
        indexFile(sessionId).writeText(
            entries.joinToString("\n") { (audioMs, wallMs) -> "$audioMs,$wallMs" }
        )
    }

    fun readTimelineIndex(sessionId: String): List<Pair<Long, Long>> {
        val f = indexFile(sessionId)
        if (!f.exists()) return emptyList()
        return runCatching {
            f.readLines().mapNotNull { line ->
                val parts = line.split(',')
                if (parts.size == 2) {
                    val a = parts[0].toLongOrNull()
                    val w = parts[1].toLongOrNull()
                    if (a != null && w != null) a to w else null
                } else null
            }
        }.getOrDefault(emptyList())
    }

    /**
     * Atomically saves window-level transcription progress so long recordings (7 min -> 2+ hours)
     * can resume seamlessly if Android interrupts the background worker.
     */
    fun writeTranscriptionCheckpoint(sessionId: String, checkpoint: TranscriptionCheckpoint) {
        runCatching {
            val target = checkpointFile(sessionId)
            val tmp = File(recordingsDir, "$sessionId.ckpt.tmp")
            tmp.writeText(encodeCheckpointJson(checkpoint))
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        }
    }

    fun readTranscriptionCheckpoint(sessionId: String): TranscriptionCheckpoint? {
        val target = checkpointFile(sessionId)
        if (!target.exists() || target.length() <= 0L) return null
        return runCatching { decodeCheckpointJson(target.readText()) }.getOrNull()
    }

    fun deleteTranscriptionCheckpoint(sessionId: String) {
        runCatching { checkpointFile(sessionId).delete() }
        runCatching { File(recordingsDir, "$sessionId.ckpt.tmp").delete() }
    }

    /**
     * Deletes the encrypted audio file, timeline index, and any transcription checkpoint,
     * returning total bytes reclaimed.
     */
    fun deleteRecording(sessionId: String): Long {
        var freed = 0L
        val audio = audioFile(sessionId)
        if (audio.exists()) {
            freed += audio.length()
            audio.delete()
        }
        val idx = indexFile(sessionId)
        if (idx.exists()) {
            freed += idx.length()
            idx.delete()
        }
        deleteTranscriptionCheckpoint(sessionId)
        return freed
    }

    companion object {
        @Volatile
        private var instance: CryptoAudioStore? = null

        fun get(context: Context): CryptoAudioStore =
            instance ?: synchronized(this) {
                instance ?: CryptoAudioStore(context.applicationContext).also { instance = it }
            }

        internal fun encodeCheckpointJson(checkpoint: TranscriptionCheckpoint): String {
            val root = JSONObject().apply {
                put("completedSamples", checkpoint.completedSamples)
                put("speakers", JSONArray().apply {
                    checkpoint.speakerCentroids.forEachIndexed { idx, (spkId, vec) ->
                        put(JSONObject().apply {
                            put("id", spkId)
                            put("count", checkpoint.speakerCounts.getOrElse(idx) { 1 })
                            put("vec", JSONArray().apply { vec.forEach { put(it.toDouble()) } })
                        })
                    }
                })
            }
            return root.toString()
        }

        internal fun decodeCheckpointJson(json: String): TranscriptionCheckpoint? {
            if (json.isBlank()) return null
            return runCatching {
                val root = JSONObject(json)
                val completedSamples = root.optLong("completedSamples", 0L)
                if (completedSamples <= 0L) return@runCatching null
                val spkArr = root.optJSONArray("speakers") ?: JSONArray()
                val centroids = mutableListOf<Pair<Int, FloatArray>>()
                val counts = mutableListOf<Int>()
                for (i in 0 until spkArr.length()) {
                    val obj = spkArr.optJSONObject(i) ?: continue
                    val id = obj.optInt("id", i)
                    val count = obj.optInt("count", 1).coerceAtLeast(1)
                    val vecArr = obj.optJSONArray("vec") ?: continue
                    val vec = FloatArray(vecArr.length()) { k -> vecArr.optDouble(k, 0.0).toFloat() }
                    if (vec.isNotEmpty()) {
                        centroids += id to vec
                        counts += count
                    }
                }
                TranscriptionCheckpoint(completedSamples, centroids, counts)
            }.getOrNull()
        }
    }
}
