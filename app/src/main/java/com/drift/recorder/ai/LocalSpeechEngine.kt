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

data class TargetLanguageOption(
    val label: String,
    val code: String?
)

val SUPPORTED_TARGET_LANGUAGES = listOf(
    TargetLanguageOption("OFF", null),
    TargetLanguageOption("ES", TranslateLanguage.SPANISH),
    TargetLanguageOption("FR", TranslateLanguage.FRENCH),
    TargetLanguageOption("DE", TranslateLanguage.GERMAN),
    TargetLanguageOption("PT", TranslateLanguage.PORTUGUESE),
    TargetLanguageOption("IT", TranslateLanguage.ITALIAN),
    TargetLanguageOption("JA", TranslateLanguage.JAPANESE),
    TargetLanguageOption("ZH", TranslateLanguage.CHINESE)
)

data class PendingUtterance(
    val timestampMs: Long,
    val samples: FloatArray
)

data class TranscriptChunk(
    val timestampMs: Long,
    val originalText: String,
    val translatedText: String?,
    val detectedLang: String
)

/**
 * Loads ONNX models from filesDir/models/ downloaded by ModelDownloader.
 * VAD and STT/translation are separated so CaptureService can record PCM
 * without stalling during Moonshine decode or ML Kit pack downloads.
 */
class LocalSpeechEngine(private val modelsDir: File) {

    private var vad: Vad? = null
    private var recognizer: OfflineRecognizer? = null
    private val langId = LanguageIdentification.getClient()
    private val translatorCache = mutableMapOf<String, Translator>()

    @Volatile
    var targetLanguageCode: String? = TranslateLanguage.SPANISH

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
                windowSize = 512,
                maxSpeechDuration = 10.0f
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

    /**
     * Fast path executed on the capture thread. Returns speech state and any
     * completed utterances ready for background STT + translation.
     */
    fun acceptAudioForVad(samples: FloatArray, elapsedMs: Long): Pair<Boolean, List<PendingUtterance>> {
        val activeVad = vad ?: return false to emptyList()
        activeVad.acceptWaveform(samples)
        val isSpeaking = activeVad.isSpeechDetected()

        val utterances = mutableListOf<PendingUtterance>()
        while (!activeVad.empty()) {
            val seg = activeVad.front()
            activeVad.pop()
            if (seg.samples.isNotEmpty()) {
                utterances += PendingUtterance(
                    timestampMs = elapsedMs,
                    samples = seg.samples.copyOf()
                )
            }
        }
        return isSpeaking to utterances
    }

    /**
     * Flushes any trailing speech in VAD when recording stops.
     */
    fun flushVad(elapsedMs: Long): List<PendingUtterance> {
        val activeVad = vad ?: return emptyList()
        activeVad.flush()
        val utterances = mutableListOf<PendingUtterance>()
        while (!activeVad.empty()) {
            val seg = activeVad.front()
            activeVad.pop()
            if (seg.samples.isNotEmpty()) {
                utterances += PendingUtterance(
                    timestampMs = elapsedMs,
                    samples = seg.samples.copyOf()
                )
            }
        }
        return utterances
    }

    suspend fun transcribeAndTranslate(
        utterance: PendingUtterance,
        onStatus: ((String?) -> Unit)? = null
    ): TranscriptChunk? = withContext(Dispatchers.Default) {
        val activeStt = recognizer ?: return@withContext null

        val stream = activeStt.createStream()
        val text = try {
            stream.acceptWaveform(utterance.samples, sampleRate = 16000)
            activeStt.decode(stream)
            activeStt.getResult(stream).text.trim()
        } finally {
            stream.release()
        }

        if (text.isEmpty()) return@withContext null

        val (lang, translated) = translateOfflineIfEnabled(text, onStatus)
        TranscriptChunk(
            timestampMs = utterance.timestampMs,
            originalText = text,
            translatedText = translated,
            detectedLang = lang
        )
    }

    private suspend fun translateOfflineIfEnabled(
        text: String,
        onStatus: ((String?) -> Unit)?
    ): Pair<String, String?> {
        val targetCode = targetLanguageCode ?: return "en" to null

        val detected = runCatching { langId.identifyLanguage(text).await() }
            .getOrDefault("und")

        val sourceCode = TranslateLanguage.fromLanguageTag(detected) ?: TranslateLanguage.ENGLISH
        if (sourceCode == targetCode) return sourceCode to null

        val pairKey = "$sourceCode->$targetCode"
        val translator = translatorCache.getOrPut(pairKey) {
            val options = TranslatorOptions.Builder()
                .setSourceLanguage(sourceCode)
                .setTargetLanguage(targetCode)
                .build()
            Translation.getClient(options)
        }

        val translated = runCatching {
            onStatus?.invoke("Preparing offline pack ($targetCode)...")
            translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
            onStatus?.invoke(null)
            translator.translate(text).await()
        }.onFailure { err ->
            onStatus?.invoke("Translation unavailable: ${err.message ?: "offline pack missing"}")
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
