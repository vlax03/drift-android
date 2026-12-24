package com.drift.recorder.ai

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File

data class TranscriptChunk(
    val timestampMs: Long,
    val originalText: String,
    val translatedText: String?,
    val detectedLang: String
)

/**
 * Loads ONNX models from filesDir/models/ downloaded by ModelDownloader.
 * Verify sherpa-onnx Kotlin config parameter names against the AAR version in app/build.gradle.kts.
 */
class LocalSpeechEngine(private val modelsDir: File) {

    private var vad: Vad? = null
    private var recognizer: OfflineRecognizer? = null
    private val langId = LanguageIdentification.getClient()
    private val translatorCache = mutableMapOf<String, Translator>()

    var targetLanguageCode: String = TranslateLanguage.SPANISH
    var translationEnabled: Boolean = true

    suspend fun initialize() = withContext(Dispatchers.Default) {
        if (recognizer != null) return@withContext

        val vadPath = File(modelsDir, "silero_vad.onnx").absolutePath
        val moonshineDir = File(modelsDir, "moonshine")

        val vadConfig = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = vadPath,
                threshold = 0.5f,
                minSilenceDuration = 0.45f,
                minSpeechDuration = 0.25f,
                windowSize = 512
            ),
            sampleRate = 16000,
            numThreads = 1,
            provider = "cpu"
        )
        vad = Vad(assetManager = null, config = vadConfig)

        val sttConfig = OfflineRecognizerConfig(
            modelConfig = OfflineModelConfig(
                moonshine = OfflineMoonshineModelConfig(
                    preprocessor = File(moonshineDir, "preprocess.onnx").absolutePath,
                    encoder = File(moonshineDir, "encode.int8.onnx").absolutePath,
                    uncachedDecoder = File(moonshineDir, "uncached_decode.int8.onnx").absolutePath,
                    cachedDecoder = File(moonshineDir, "cached_decode.int8.onnx").absolutePath
                ),
                tokens = File(moonshineDir, "tokens.txt").absolutePath,
                numThreads = 3,
                provider = "cpu"
            )
        )
        // Optional air-gapped multilingual swap (zero Google SDKs):
        // Replace moonshine with OfflineWhisperModelConfig(encoder, decoder, language="", task="translate")
        recognizer = OfflineRecognizer(assetManager = null, config = sttConfig)
    }

    suspend fun feedAudio(
        samples: FloatArray,
        elapsedMs: Long,
        onSegmentReady: (TranscriptChunk) -> Unit
    ): Boolean = withContext(Dispatchers.Default) {
        val activeVad = vad ?: return@withContext false
        val activeStt = recognizer ?: return@withContext false

        activeVad.acceptWaveform(samples)
        val isSpeaking = activeVad.isSpeechDetected()

        while (!activeVad.empty()) {
            val speechSegment = activeVad.front()
            activeVad.pop()

            val stream = activeStt.createStream()
            stream.acceptWaveform(speechSegment.samples, sampleRate = 16000)
            activeStt.decode(stream)
            val text = activeStt.getResult(stream).text.trim()
            stream.release()

            if (text.isNotEmpty()) {
                val (lang, translated) = translateOfflineIfEnabled(text)
                onSegmentReady(
                    TranscriptChunk(
                        timestampMs = elapsedMs,
                        originalText = text,
                        translatedText = translated,
                        detectedLang = lang
                    )
                )
            }
        }
        isSpeaking
    }

    private suspend fun translateOfflineIfEnabled(text: String): Pair<String, String?> {
        if (!translationEnabled) return "en" to null

        val detected = runCatching { langId.identifyLanguage(text).await() }
            .getOrDefault("und")

        val sourceCode = TranslateLanguage.fromLanguageTag(detected) ?: TranslateLanguage.ENGLISH
        if (sourceCode == targetLanguageCode) return sourceCode to null

        val pairKey = "$sourceCode->$targetLanguageCode"
        val translator = translatorCache.getOrPut(pairKey) {
            val options = TranslatorOptions.Builder()
                .setSourceLanguage(sourceCode)
                .setTargetLanguage(targetLanguageCode)
                .build()
            Translation.getClient(options)
        }

        val translated = runCatching {
            translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
            translator.translate(text).await()
        }.getOrNull()

        return sourceCode to translated
    }

    fun release() {
        vad?.release()
        recognizer?.release()
        translatorCache.values.forEach { it.close() }
        translatorCache.clear()
        vad = null
        recognizer = null
    }
}
