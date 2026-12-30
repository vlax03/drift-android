package com.drift.recorder.ai

import android.content.Context
import com.drift.recorder.data.ActionItemEntity
import com.drift.recorder.data.DriftLog
import com.drift.recorder.data.DriftSettings
import com.drift.recorder.data.MeetingSummaryEntity
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.data.SegmentEntity
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.Executors

internal data class ParsedLlmActionItem(
    val owner: String,
    val task: String,
    val deadlineRaw: String
)

internal data class ParsedLlmSummary(
    val overview: String,
    val keyPoints: List<String>,
    val decisions: List<String>,
    val actionItems: List<ParsedLlmActionItem>
)

/**
 * 100% offline, RAM-safe on-device LLM meeting summarizer powered by Google LiteRT-LM
 * (Qwen3 1.7B INT4).
 *
 * Memory & reliability guarantees:
 * - Never keeps the LLM loaded between runs: initializes on a dedicated single-thread executor,
 *   generates the summary, and immediately closes both Conversation and Engine in `finally` so
 *   native memory (~0.9-1.1 GB) is returned to Android before syncing or subsequent recordings.
 * - Checks live available RAM before loading; falls back cleanly to [LocalMeetingSummarizer]
 *   on low-RAM devices or if the optional AI Summary model has not been downloaded yet.
 * - Tries GPU (OpenCL) acceleration first and automatically falls back to CPU (XNNPACK) if GPU
 *   engine creation fails on a given device/driver.
 * - Handles arbitrary recording lengths via bounded map-reduce chunking (fresh Conversation per
 *   chunk so the 4,096-token KV cache never overflows).
 */
object LocalLlmSummarizer {

    private const val LOG_CAT = "LlmSummary"
    const val ENGINE_LABEL_LLM = "Local AI · Qwen3 1.7B"
    const val MAX_SINGLE_PASS_CHARS = 7_000
    const val MAP_CHUNK_MAX_CHARS = 6_200
    const val MAX_MAP_CHUNKS = 10
    const val CONTEXT_MAX_TOKENS = 4_096

    private val THINK_BLOCK_REGEX = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)
    private val UNCLOSED_THINK_REGEX = Regex("<think>[\\s\\S]*$", RegexOption.IGNORE_CASE)
    private val CODE_FENCE_REGEX = Regex("^```(?:json)?\\s*|\\s*```$", RegexOption.IGNORE_CASE)
    private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
    private val WHITESPACE_REGEX = Regex("\\s+")

    private val SYSTEM_INSTRUCTION = """
        You are an offline meeting & voice-note analyst.
        Write clear, natural, coherent summaries in your own words — NEVER copy-paste raw spoken filler or verbatim transcript sentences.
        Be factual and grounded strictly in the transcript. Never invent facts, names, or action items that were not discussed.
        Always respond with a single valid JSON object and no extra commentary.
    """.trimIndent()

    fun isAiSummaryEngine(engineLabel: String?): Boolean =
        !engineLabel.isNullOrBlank() && engineLabel.startsWith("Local AI", ignoreCase = true)

    /**
     * Generates the best available on-device summary:
     * 1. Uses LiteRT-LM (Qwen3 1.7B) when enabled, downloaded, and device RAM has headroom.
     * 2. Falls back cleanly to [LocalMeetingSummarizer] if the LLM isn't installed, RAM is tight,
     *    or inference throws an unexpected native error.
     */
    suspend fun summarizeBestAvailable(
        context: Context,
        recording: RecordingEntity,
        segments: List<SegmentEntity>,
        settings: DriftSettings,
        zoneId: ZoneId = ZoneId.systemDefault(),
        onProgress: (stage: String, fraction: Float) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false }
    ): LocalSummaryResult {
        if (segments.isEmpty()) {
            return LocalMeetingSummarizer.summarize(recording, segments, zoneId)
        }

        val appContext = context.applicationContext
        val downloader = ModelDownloader(appContext)
        val modelFile = downloader.summaryLlmFile()

        if (!settings.useLocalLlmSummary) {
            DriftLog.i(LOG_CAT, "rec=${DriftLog.shortId(recording.id)} AI LLM disabled in settings; using quick draft")
            return LocalMeetingSummarizer.summarize(recording, segments, zoneId)
        }
        if (!downloader.isSummaryModelReady() || !modelFile.exists()) {
            DriftLog.i(LOG_CAT, "rec=${DriftLog.shortId(recording.id)} AI LLM not downloaded; using quick draft")
            return LocalMeetingSummarizer.summarize(recording, segments, zoneId)
        }
        if (!downloader.hasAvailableRamForSummaryModel(appContext)) {
            DriftLog.w(LOG_CAT, "rec=${DriftLog.shortId(recording.id)} available RAM tight for LLM; falling back to quick draft")
            return LocalMeetingSummarizer.summarize(recording, segments, zoneId)
        }
        if (isCancelled()) {
            return LocalMeetingSummarizer.summarize(recording, segments, zoneId)
        }

        val startMs = System.currentTimeMillis()
        return runCatching {
            summarizeWithLiteRtLm(
                context = appContext,
                modelPath = modelFile.absolutePath,
                recording = recording,
                segments = segments,
                zoneId = zoneId,
                onProgress = onProgress,
                isCancelled = isCancelled
            )
        }.onSuccess { res ->
            DriftLog.i(
                LOG_CAT,
                "rec=${DriftLog.shortId(recording.id)} LLM summary complete points=${res.keyPoints.size} decisions=${res.decisions.size} actions=${res.actionItems.size} elapsedMs=${System.currentTimeMillis() - startMs}"
            )
        }.getOrElse { err ->
            DriftLog.w(
                LOG_CAT,
                "rec=${DriftLog.shortId(recording.id)} LLM summary failed (${err.javaClass.simpleName}: ${err.message}); falling back to quick draft",
                err
            )
            LocalMeetingSummarizer.summarize(recording, segments, zoneId)
        }
    }

    private suspend fun summarizeWithLiteRtLm(
        context: Context,
        modelPath: String,
        recording: RecordingEntity,
        segments: List<SegmentEntity>,
        zoneId: ZoneId,
        onProgress: (stage: String, fraction: Float) -> Unit,
        isCancelled: () -> Boolean
    ): LocalSummaryResult {
        val participants = segments.map { it.speakerLabel.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val meetingDate = Instant.ofEpochMilli(recording.createdAtMs)
            .atZone(zoneId)
            .toLocalDate()
        val cacheDir = File(context.cacheDir, "litert_lm_cache").apply { mkdirs() }.absolutePath

        // Single-owner thread strictly executes initialize -> inference -> close in order
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "Drift-LiteRT-LM").apply { isDaemon = true }
        }
        val dispatcher = executor.asCoroutineDispatcher()

        return try {
            withContext(dispatcher) {
                onProgress("Loading AI summary model...", 0.12f)
                val (engine, backendLabel) = initializeEngineWithFallback(modelPath, cacheDir)
                DriftLog.i(LOG_CAT, "rec=${DriftLog.shortId(recording.id)} LiteRT-LM engine initialized on $backendLabel")

                try {
                    val chunks = chunkTranscriptSegments(segments, MAP_CHUNK_MAX_CHARS, MAX_MAP_CHUNKS)
                    check(chunks.isNotEmpty()) { "No transcript content to summarize" }

                    val rawJson = if (chunks.size == 1 && chunks[0].length <= MAX_SINGLE_PASS_CHARS) {
                        if (isCancelled()) error("Summarization cancelled")
                        onProgress("Writing coherent summary...", 0.45f)
                        runSingleTurn(
                            engine = engine,
                            prompt = buildSinglePassPrompt(
                                title = recording.title,
                                meetingDate = meetingDate,
                                participants = participants,
                                transcriptChunk = chunks[0]
                            )
                        )
                    } else {
                        val chunkNotes = mutableListOf<String>()
                        chunks.forEachIndexed { idx, chunk ->
                            if (isCancelled()) error("Summarization cancelled")
                            val frac = 0.20f + (idx.toFloat() / chunks.size.coerceAtLeast(1)) * 0.55f
                            onProgress("Analyzing part ${idx + 1}/${chunks.size}...", frac)
                            val note = runSingleTurn(
                                engine = engine,
                                prompt = buildMapChunkPrompt(
                                    partIndex = idx + 1,
                                    totalParts = chunks.size,
                                    meetingDate = meetingDate,
                                    transcriptChunk = chunk
                                )
                            )
                            val cleanedNote = stripThinkingAndFences(note).trim()
                            if (cleanedNote.isNotEmpty()) {
                                chunkNotes += "Part ${idx + 1}:\n$cleanedNote"
                            }
                        }
                        if (isCancelled()) error("Summarization cancelled")
                        onProgress("Synthesizing final summary...", 0.82f)
                        val combinedNotes = chunkNotes.joinToString("\n\n").take(MAX_SINGLE_PASS_CHARS)
                        runSingleTurn(
                            engine = engine,
                            prompt = buildReducePrompt(
                                title = recording.title,
                                meetingDate = meetingDate,
                                participants = participants,
                                combinedChunkNotes = combinedNotes
                            )
                        )
                    }

                    onProgress("Finalizing action items...", 0.94f)
                    val parsed = parseLlmSummaryResponse(rawJson)
                        ?: error("LLM returned unparseable summary output")

                    buildLocalSummaryResult(
                        recording = recording,
                        segments = segments,
                        participants = participants,
                        meetingDate = meetingDate,
                        parsed = parsed
                    )
                } finally {
                    // Release all native weights immediately so RAM is free before Drive sync
                    runCatching { engine.close() }
                }
            }
        } finally {
            executor.shutdown()
        }
    }

    /**
     * Tries GPU (OpenCL) first for faster prefill & lower RSS, then automatically falls back
     * to CPU (XNNPACK) if GPU engine initialization fails (e.g. Exynos ANGLE-CL devices).
     * Never calls `close()` on an Engine whose `initialize()` threw.
     */
    private fun initializeEngineWithFallback(
        modelPath: String,
        cacheDir: String
    ): Pair<Engine, String> {
        val gpuAttempt = runCatching {
            val cfg = EngineConfig(
                modelPath = modelPath,
                backend = Backend.GPU(),
                maxNumTokens = CONTEXT_MAX_TOKENS,
                cacheDir = cacheDir
            )
            Engine(cfg).also { it.initialize() }
        }
        if (gpuAttempt.isSuccess) {
            return gpuAttempt.getOrThrow() to "GPU"
        }
        DriftLog.w(
            LOG_CAT,
            "LiteRT-LM GPU init unavailable (${gpuAttempt.exceptionOrNull()?.message}); falling back to CPU"
        )
        val cpuCfg = EngineConfig(
            modelPath = modelPath,
            backend = Backend.CPU(),
            maxNumTokens = CONTEXT_MAX_TOKENS,
            cacheDir = cacheDir
        )
        val cpuEngine = Engine(cpuCfg).also { it.initialize() }
        return cpuEngine to "CPU"
    }

    /**
     * Opens a fresh Conversation for a single prompt, runs with thinking disabled (Qwen3),
     * and closes the Conversation immediately to guarantee zero KV-cache carryover or leaks.
     */
    private fun runSingleTurn(engine: Engine, prompt: String): String {
        val convConfig = ConversationConfig(
            systemInstruction = Contents.of(SYSTEM_INSTRUCTION),
            samplerConfig = SamplerConfig(
                topK = 20,
                topP = 0.90,
                temperature = 0.25
            )
        )
        return engine.createConversation(convConfig).use { conversation ->
            val response = conversation.sendMessage(
                prompt,
                extraContext = mapOf("enable_thinking" to false)
            )
            response.toString()
        }
    }

    internal fun formatSegmentLine(seg: SegmentEntity): String {
        val spk = seg.speakerLabel.trim().ifEmpty { "Speaker 1" }
        val text = seg.originalText.replace(WHITESPACE_REGEX, " ").trim()
        return if (text.isEmpty()) "" else "$spk: $text"
    }

    /**
     * Splits a transcript along segment boundaries into bounded chronological chunks that fit
     * safely inside the 4,096-token context window.
     */
    internal fun chunkTranscriptSegments(
        segments: List<SegmentEntity>,
        maxChunkChars: Int = MAP_CHUNK_MAX_CHARS,
        maxChunks: Int = MAX_MAP_CHUNKS
    ): List<String> {
        val lines = segments.map(::formatSegmentLine).filter { it.isNotEmpty() }
        if (lines.isEmpty()) return emptyList()

        val chunks = mutableListOf<String>()
        val current = StringBuilder()

        for (rawLine in lines) {
            val line = if (rawLine.length > maxChunkChars) rawLine.take(maxChunkChars) else rawLine
            if (current.isNotEmpty() && current.length + 1 + line.length > maxChunkChars) {
                chunks += current.toString()
                current.clear()
            }
            if (current.isNotEmpty()) current.append('\n')
            current.append(line)
        }
        if (current.isNotEmpty()) {
            chunks += current.toString()
        }

        if (chunks.size <= maxChunks) return chunks

        // Evenly sample across the full timeline (always preserving opening & closing chunks)
        val sampled = mutableListOf<String>()
        val lastIdx = chunks.lastIndex
        for (i in 0 until maxChunks) {
            val mappedIdx = ((i.toDouble() / (maxChunks - 1).coerceAtLeast(1)) * lastIdx).toInt()
                .coerceIn(0, lastIdx)
            sampled += chunks[mappedIdx]
        }
        return sampled
    }

    internal fun buildSinglePassPrompt(
        title: String,
        meetingDate: LocalDate,
        participants: List<String>,
        transcriptChunk: String
    ): String {
        val peopleLine = if (participants.isNotEmpty()) participants.joinToString(", ") else "Unknown"
        return """
            Summarize this recorded conversation so the reader can understand what was discussed without reading the full transcript.

            Recording title: $title
            Date: $meetingDate
            Speakers: $peopleLine

            Return ONLY valid JSON with this exact schema:
            {
              "overview": "2 to 4 clear sentences synthesizing what the conversation was about, the main topics/concepts explained, and any conclusions. Write in coherent prose in your own words rather than quoting raw spoken lines.",
              "key_points": ["3 to 6 concise, self-contained bullet points covering the core topics, technical details, or ideas discussed"],
              "decisions": ["Concrete decisions or agreements reached, or [] if none"],
              "action_items": [
                {
                  "owner": "Speaker name or Unassigned",
                  "task": "Clear, specific next step or follow-up task",
                  "deadline": "Spoken due date/timeframe if mentioned, else empty string"
                }
              ]
            }

            Rules:
            - If no action items or follow-up tasks were mentioned, return "action_items": [].
            - Clean up obvious speech-to-text stutters or filler words, but stay strictly truthful to the transcript.
            - Keep each key point under 25 words.

            TRANSCRIPT:
            $transcriptChunk
        """.trimIndent()
    }

    internal fun buildMapChunkPrompt(
        partIndex: Int,
        totalParts: Int,
        meetingDate: LocalDate,
        transcriptChunk: String
    ): String = """
        Extract concise structured notes from Part $partIndex of $totalParts of a recorded conversation (Date: $meetingDate).
        Summarize in your own words (do NOT copy raw spoken lines verbatim).

        Return ONLY valid JSON:
        {
          "summary": "2 to 3 sentences explaining what was discussed in this part",
          "key_points": ["2 to 4 concise bullet points"],
          "decisions": ["Any clear decisions reached, or []"],
          "action_items": [{"owner": "Speaker", "task": "Next step", "deadline": "Due date or empty string"}]
        }

        TRANSCRIPT PART $partIndex/$totalParts:
        $transcriptChunk
    """.trimIndent()

    internal fun buildReducePrompt(
        title: String,
        meetingDate: LocalDate,
        participants: List<String>,
        combinedChunkNotes: String
    ): String {
        val peopleLine = if (participants.isNotEmpty()) participants.joinToString(", ") else "Unknown"
        return """
            Combine these section notes from one recorded conversation into a single cohesive final summary.

            Recording title: $title
            Date: $meetingDate
            Speakers: $peopleLine

            Return ONLY valid JSON with this exact schema:
            {
              "overview": "2 to 4 clear, cohesive sentences explaining what was discussed overall and any main conclusions.",
              "key_points": ["3 to 6 deduplicated, concise key takeaways across the entire conversation"],
              "decisions": ["Deduplicated concrete decisions or agreements, or [] if none"],
              "action_items": [
                {
                  "owner": "Speaker name or Unassigned",
                  "task": "Clear, specific next step",
                  "deadline": "Due date/timeframe if mentioned, else empty string"
                }
              ]
            }

            If there were no real action items, return "action_items": [].

            SECTION NOTES:
            $combinedChunkNotes
        """.trimIndent()
    }

    internal fun stripThinkingAndFences(raw: String): String =
        raw.replace(THINK_BLOCK_REGEX, "")
            .replace(UNCLOSED_THINK_REGEX, "")
            .trim()
            .replace(CODE_FENCE_REGEX, "")
            .trim()

    /**
     * Parses the LLM output defensively: strips `<think>` tags and markdown fences, locates the
     * JSON object, handles snake_case/camelCase keys, and gracefully salvages plain-text output
     * if a model ignored the JSON wrapper.
     */
    internal fun parseLlmSummaryResponse(rawResponse: String): ParsedLlmSummary? {
        val cleaned = stripThinkingAndFences(rawResponse)
        if (cleaned.isBlank()) return null

        val jsonCandidate = extractJsonObjectString(cleaned)
        if (jsonCandidate != null) {
            val parsedObj = runCatching { JSONObject(jsonCandidate) }.getOrNull()
            if (parsedObj != null) {
                val overview = (
                    parsedObj.optString("overview", "").takeIf { it.isNotBlank() }
                        ?: parsedObj.optString("summary", "")
                    ).replace(WHITESPACE_REGEX, " ").trim()

                val keyPoints = readStringArray(
                    parsedObj.optJSONArray("key_points") ?: parsedObj.optJSONArray("keyPoints"),
                    maxItems = 6
                )
                val decisions = readStringArray(
                    parsedObj.optJSONArray("decisions"),
                    maxItems = 5
                )
                val actionItems = readActionItemsArray(
                    parsedObj.optJSONArray("action_items") ?: parsedObj.optJSONArray("actionItems")
                )

                val effectiveOverview = overview.ifBlank {
                    keyPoints.take(3).joinToString(" ") { ensurePeriod(it) }
                }
                if (effectiveOverview.isNotBlank()) {
                    return ParsedLlmSummary(
                        overview = effectiveOverview,
                        keyPoints = keyPoints,
                        decisions = decisions,
                        actionItems = actionItems
                    )
                }
            }
        }

        // Plain-text fallback if model produced clean prose without JSON braces
        val plainLines = cleaned.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("{") && !it.startsWith("}") }
        if (plainLines.isEmpty()) return null

        val bullets = plainLines
            .filter { it.startsWith("-") || it.startsWith("*") || it.startsWith("•") }
            .map { it.trimStart('-', '*', '•', ' ').trim() }
            .filter { it.length >= 6 }
            .take(6)
        val prose = plainLines
            .filterNot { it.startsWith("-") || it.startsWith("*") || it.startsWith("•") }
            .joinToString(" ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
            .take(600)

        val fallbackOverview = prose.ifBlank { bullets.take(3).joinToString(" ") { ensurePeriod(it) } }
        if (fallbackOverview.length < 15) return null

        return ParsedLlmSummary(
            overview = fallbackOverview,
            keyPoints = bullets,
            decisions = emptyList(),
            actionItems = emptyList()
        )
    }

    internal fun buildLocalSummaryResult(
        recording: RecordingEntity,
        segments: List<SegmentEntity>,
        participants: List<String>,
        meetingDate: LocalDate,
        parsed: ParsedLlmSummary,
        nowMs: Long = System.currentTimeMillis()
    ): LocalSummaryResult {
        val defaultOwner = participants.firstOrNull() ?: "Unassigned"
        val seenTasks = mutableListOf<Set<String>>()
        val actionEntities = mutableListOf<ActionItemEntity>()

        for (rawItem in parsed.actionItems) {
            val task = rawItem.task.replace(WHITESPACE_REGEX, " ").trim().take(180)
            if (task.length < 5) continue
            val lowerTask = task.lowercase(Locale.US)
            if (lowerTask == "none" || lowerTask == "n/a" || lowerTask.startsWith("no action item")) continue

            val taskTokens = contentTokens(task)
            if (taskTokens.isNotEmpty() && seenTasks.any { jaccard(it, taskTokens) >= 0.7 }) continue
            seenTasks += taskTokens

            val owner = resolveOwnerName(rawItem.owner, participants, defaultOwner)
            val deadlineSearchText = listOf(rawItem.deadlineRaw, task)
                .filter { it.isNotBlank() }
                .joinToString(" ")
            val resolvedDeadline = LocalMeetingSummarizer.extractDeadline(deadlineSearchText, meetingDate)
            val displayDeadline = resolvedDeadline?.display
                ?: rawItem.deadlineRaw.trim().takeIf {
                    it.isNotEmpty() &&
                        !it.equals("none", ignoreCase = true) &&
                        !it.equals("n/a", ignoreCase = true) &&
                        !it.equals("null", ignoreCase = true)
                }.orEmpty()

            val sourceTs = matchBestSegmentTimestamp(task, owner, segments)
            actionEntities += ActionItemEntity(
                recordingId = recording.id,
                owner = owner,
                task = task.replaceFirstChar { it.uppercaseChar() },
                deadline = displayDeadline,
                deadlineIso = resolvedDeadline?.isoDate,
                completed = false,
                sourceTimestampMs = sourceTs
            )
            if (actionEntities.size >= 15) break
        }

        val summaryEntity = MeetingSummaryEntity(
            recordingId = recording.id,
            overview = parsed.overview.trim(),
            keyPointsJson = LocalMeetingSummarizer.encodeStringList(parsed.keyPoints),
            decisionsJson = LocalMeetingSummarizer.encodeStringList(parsed.decisions),
            participantsCsv = participants.joinToString(", "),
            engineLabel = ENGINE_LABEL_LLM,
            generatedAtMs = nowMs
        )

        return LocalSummaryResult(
            summary = summaryEntity,
            actionItems = actionEntities,
            keyPoints = parsed.keyPoints,
            decisions = parsed.decisions,
            participants = participants
        )
    }

    internal fun matchBestSegmentTimestamp(
        task: String,
        owner: String,
        segments: List<SegmentEntity>
    ): Long {
        if (segments.isEmpty()) return 0L
        val taskTokens = contentTokens(task)
        if (taskTokens.isEmpty()) return segments.first().timestampMs

        var bestTs = segments.first().timestampMs
        var bestScore = -1.0
        for (seg in segments) {
            val segTokens = contentTokens(seg.originalText)
            if (segTokens.isEmpty()) continue
            val overlap = taskTokens.count { it in segTokens }.toDouble() / taskTokens.size.toDouble()
            val speakerBonus = if (seg.speakerLabel.equals(owner, ignoreCase = true)) 0.15 else 0.0
            val score = overlap + speakerBonus
            if (score > bestScore) {
                bestScore = score
                bestTs = seg.timestampMs
            }
        }
        return bestTs
    }

    private fun resolveOwnerName(
        rawOwner: String,
        participants: List<String>,
        fallback: String
    ): String {
        val cleaned = rawOwner.replace(WHITESPACE_REGEX, " ").trim()
        if (cleaned.isEmpty() ||
            cleaned.equals("null", ignoreCase = true) ||
            cleaned.equals("none", ignoreCase = true) ||
            cleaned.equals("unknown", ignoreCase = true)
        ) {
            return fallback
        }
        val exact = participants.firstOrNull { it.equals(cleaned, ignoreCase = true) }
        return exact ?: cleaned.take(40)
    }

    private fun extractJsonObjectString(text: String): String? {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return text.substring(start, end + 1)
    }

    private fun readStringArray(arr: JSONArray?, maxItems: Int): List<String> {
        if (arr == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val raw = arr.optString(i, "").replace(WHITESPACE_REGEX, " ").trim()
            if (raw.length < 4) continue
            val lower = raw.lowercase(Locale.US)
            if (lower == "none" || lower == "n/a" || lower == "none mentioned") continue
            if (out.none { it.equals(raw, ignoreCase = true) }) {
                out += raw.replaceFirstChar { it.uppercaseChar() }
            }
            if (out.size >= maxItems) break
        }
        return out
    }

    private fun readActionItemsArray(arr: JSONArray?): List<ParsedLlmActionItem> {
        if (arr == null) return emptyList()
        val out = mutableListOf<ParsedLlmActionItem>()
        for (i in 0 until arr.length()) {
            val elem = arr.opt(i) ?: continue
            when (elem) {
                is JSONObject -> {
                    val task = (
                        elem.optString("task", "").takeIf { it.isNotBlank() }
                            ?: elem.optString("action", "")
                        ).trim()
                    if (task.isNotEmpty()) {
                        out += ParsedLlmActionItem(
                            owner = elem.optString("owner", "").ifBlank { elem.optString("assignee", "") }.trim(),
                            task = task,
                            deadlineRaw = elem.optString("deadline", "").ifBlank { elem.optString("due", "") }.trim()
                        )
                    }
                }
                is String -> {
                    val t = elem.trim()
                    if (t.length >= 5) {
                        out += ParsedLlmActionItem(owner = "", task = t, deadlineRaw = "")
                    }
                }
            }
        }
        return out
    }

    private fun contentTokens(text: String): Set<String> =
        text.lowercase(Locale.US)
            .split(NON_ALNUM_REGEX)
            .filter { it.length >= 3 }
            .toSet()

    private fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val inter = a.count { it in b }
        val union = a.size + b.size - inter
        return if (union <= 0) 0.0 else inter.toDouble() / union.toDouble()
    }

    private fun ensurePeriod(s: String): String {
        val t = s.trim()
        if (t.isEmpty()) return t
        return if (t.last() in charArrayOf('.', '!', '?')) t else "$t."
    }
}
