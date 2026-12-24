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

    fun openEncryptedOutput(sessionId: String): Pair<File, OutputStream> {
        val file = File(recordingsDir, "$sessionId.pcm.enc")
        val rawOut = FileOutputStream(file)
        // Session ID bound as Associated Data (AAD) prevents file-swapping attacks
        val encryptedOut = streamingAead.newEncryptingStream(rawOut, sessionId.toByteArray())
        return file to encryptedOut
    }

    fun openDecryptedInput(sessionId: String): InputStream {
        val file = File(recordingsDir, "$sessionId.pcm.enc")
        return streamingAead.newDecryptingStream(FileInputStream(file), sessionId.toByteArray())
    }

    fun openSeekableDecryptedChannel(sessionId: String): SeekableByteChannel {
        val file = File(recordingsDir, "$sessionId.pcm.enc")
        val fileChannel = FileChannel.open(file.toPath(), StandardOpenOption.READ)
        return streamingAead.newSeekableDecryptingChannel(fileChannel, sessionId.toByteArray())
    }

    fun deleteRecording(sessionId: String) {
        File(recordingsDir, "$sessionId.pcm.enc").delete()
    }
}
