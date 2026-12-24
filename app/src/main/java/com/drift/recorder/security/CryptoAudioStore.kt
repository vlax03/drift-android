package com.drift.recorder.security

import android.content.Context
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import com.google.crypto.tink.streamingaead.StreamingAeadConfig
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.file.StandardOpenOption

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
     * Saves burst timeline mapping (audioOffsetMs,wallClockMs) for speech-trimmed recordings
     * so offline charging transcription restores exact real-world timestamps.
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
     * Deletes the encrypted audio file and timeline index, returning total bytes reclaimed.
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
        return freed
    }

    companion object {
        @Volatile
        private var instance: CryptoAudioStore? = null

        fun get(context: Context): CryptoAudioStore =
            instance ?: synchronized(this) {
                instance ?: CryptoAudioStore(context.applicationContext).also { instance = it }
            }
    }
}
