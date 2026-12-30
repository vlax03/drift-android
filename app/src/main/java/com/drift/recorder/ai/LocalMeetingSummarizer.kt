package com.drift.recorder.ai

import com.drift.recorder.data.ActionItemEntity
import com.drift.recorder.data.MeetingSummaryEntity
import com.drift.recorder.data.RecordingEntity
import com.drift.recorder.data.SegmentEntity
import org.json.JSONArray
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.Month
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import kotlin.math.ln

data class ExtractedDeadline(
    val display: String,
    val isoDate: String?
)

data class LocalSummaryResult(
    val summary: MeetingSummaryEntity,
    val actionItems: List<ActionItemEntity>,
    val keyPoints: List<String>,
    val decisions: List<String>,
    val participants: List<String>
)

/**
 * 100% offline, zero-dependency, on-device meeting summarizer.
 *
 * Extracts:
 * - Concise discussion overview + salience-ranked key points (TF-IDF extractive scoring)
 * - Key decisions & agreements
 * - Party-attributed action items (1st-person, 2nd-person, named-person, and joint commitments)
 * - Resolved calendar deadlines anchored to the recording date (e.g. "by Friday" -> ISO date)
 */
object LocalMeetingSummarizer {

    const val ENGINE_LABEL = "Local On-Device"

    private data class ScoredSentence(
        val index: Int,
        val speaker: String,
        val text: String,
        val timestampMs: Long,
        val tokens: Set<String>,
        val score: Double
    )

    private val DISPLAY_DATE_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US)

    private val ISO_DATE_FMT: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE

    private val STOP_WORDS = setOf(
        "a", "about", "actually", "after", "again", "all", "also", "am", "an", "and", "any",
        "are", "as", "at", "back", "basically", "be", "because", "been", "before", "being",
        "between", "both", "but", "by", "can", "come", "could", "did", "do", "does", "doing",
        "done", "down", "during", "each", "even", "ever", "every", "for", "from", "get", "getting",
        "give", "go", "going", "good", "got", "great", "had", "has", "have", "having", "he",
        "her", "here", "hey", "him", "his", "how", "i", "if", "im", "in", "into", "is", "it",
        "its", "just", "kind", "know", "like", "literally", "little", "look", "lot", "make",
        "may", "maybe", "me", "mean", "might", "more", "most", "much", "my", "no", "not", "now",
        "of", "off", "oh", "ok", "okay", "on", "one", "only", "or", "other", "our", "out", "over",
        "really", "right", "said", "same", "say", "see", "she", "should", "so", "some", "something",
        "sort", "still", "stuff", "sure", "take", "talk", "talking", "than", "thank", "thanks",
        "that", "thats", "the", "their", "them", "then", "there", "these", "they", "thing",
        "things", "think", "this", "those", "though", "through", "time", "to", "too", "try",
        "uh", "um", "up", "us", "use", "very", "want", "was", "way", "we", "well", "were", "what",
        "when", "where", "which", "while", "who", "why", "will", "with", "would", "yeah", "yep",
        "yes", "yet", "you", "your", "youre"
    )

    private val ACTION_VERBS = setOf(
        "add", "arrange", "ask", "assign", "book", "bring", "build", "call", "check", "clean",
        "close", "collect", "complete", "confirm", "contact", "coordinate", "create", "deliver",
        "draft", "drop", "edit", "email", "file", "finalize", "find", "finish", "fix", "follow",
        "forward", "gather", "get", "give", "handle", "inspect", "install", "invite", "invoice",
        "keep", "look", "mail", "make", "measure", "meet", "message", "note", "notify", "order",
        "organize", "pass", "pay", "pick", "plan", "post", "prepare", "print", "provide", "pull",
        "put", "quote", "reach", "read", "record", "register", "remind", "repair", "replace",
        "reply", "report", "request", "research", "resolve", "review", "revise", "run", "schedule",
        "send", "set", "setup", "share", "ship", "sign", "start", "submit", "summarize", "sync",
        "take", "talk", "test", "text", "track", "transfer", "update", "upload", "verify", "visit",
        "write"
    )

    private val LEADING_FILLER_REGEX = Regex(
        "^(?:(?:so|okay|ok|alright|all right|yeah|yes|well|um|uh|hey|hi|listen|actually|basically|right|sure|great|perfect|awesome|look|anyway)[,\\s]+)+",
        RegexOption.IGNORE_CASE
    )

    private val FIRST_PERSON_COMMIT_REGEX = Regex(
        "\\b(?:i['’]ll|i will|i['’]m going to|i am going to|i['’]m gonna|i need to|i have to|i gotta|i should|i can|let me|my action item(?: is)?(?: to)?)\\b\\s+(.+)",
        RegexOption.IGNORE_CASE
    )

    private val SECOND_PERSON_DELEGATE_REGEX = Regex(
        "\\b(?:can you|could you|would you|will you|you['’]ll|you will|you['’]re going to|you need to|you should|you have to|make sure you|please)\\b\\s+(.+)",
        RegexOption.IGNORE_CASE
    )

    private val JOINT_COMMIT_REGEX = Regex(
        "\\b(?:we['’]ll|we will|we['’]re going to|we need to|we should|we have to|let['’]s|let us)\\b\\s+(.+)",
        RegexOption.IGNORE_CASE
    )

    private val EXPLICIT_ACTION_REGEX = Regex(
        "\\b(?:action item|todo|to-do|follow[-\\s]?up|next step)\\s*[:\\-]?\\s+(.+)",
        RegexOption.IGNORE_CASE
    )

    private val DECISION_REGEX = Regex(
        "\\b(?:we agreed|agreed to|agreed on|we decided|decided to|decision is|let['’]s go with|we['’]ll go with|we will go with|confirmed that|we confirmed|approved|finalized|settled on|locked in|moving forward with|plan is to|we['’]re going with)\\b",
        RegexOption.IGNORE_CASE
    )

    private val CLAUSE_SPLIT_REGEX = Regex(
        "(?<=[.!?])\\s+|\\s*;\\s*|\\s*,\\s+(?=(?:and\\s+)?(?:i['’]ll|i will|i need to|can you|could you|will you|you['’]ll|you need to|we['’]ll|we need to|let['’]s)\\b)",
        RegexOption.IGNORE_CASE
    )

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val SENTENCE_SPLIT_REGEX = Regex("(?<=[.!?])\\s+")
    private val DIGIT_REGEX = Regex("\\d")
    private val NON_ALPHA_REGEX = Regex("[^a-z]+")
    private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
    private val LEADING_TASK_FILLER_REGEX = Regex(
        "^(?:to|just|probably|definitely|make sure to|try to|go ahead and)\\s+",
        RegexOption.IGNORE_CASE
    )
    private val ISO_DATE_REGEX = Regex("\\b(20\\d{2})-(0?[1-9]|1[0-2])-(0?[1-9]|[12]\\d|3[01])\\b")
    private val MONTH_DAY_REGEX = Regex("\\b(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t|tember)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\\s+(\\d{1,2})(?:st|nd|rd|th)?(?:,?\\s*(20\\d{2}))?\\b")
    private val SLASH_DATE_REGEX = Regex("\\b(?:by|before|on|due|until)\\s+(0?[1-9]|1[0-2])/(0?[1-9]|[12]\\d|3[01])(?:/(20\\d{2}|\\d{2}))?\\b")
    private val RELATIVE_OFFSET_REGEX = Regex("\\bin\\s+(\\d+|one|two|three|four|five|six|seven|eight|nine|ten|fourteen|thirty)\\s+(day|days|week|weeks)\\b")
    private val TODAY_REGEX = Regex("\\b(?:today|tonight|end of (?:the )?day|eod|cob|close of business)\\b")
    private val EOD_REGEX = Regex("\\b(?:eod|end of (?:the )?day|cob|close of business)\\b")
    private val TOMORROW_REGEX = Regex("\\btomorrow\\b")
    private val EOW_REGEX = Regex("\\b(?:end of (?:the |this )?week|eow)\\b")
    private val EOM_REGEX = Regex("\\b(?:end of (?:the |this )?month|eom)\\b")
    private val WEEKDAY_REGEX = Regex("\\b(?:(next|this|by|before|on|until|due)\\s+)?(monday|tuesday|wednesday|thursday|friday|saturday|sunday)\\b")
    private val WEEKDAY_CONTEXT_REGEX = Regex("\\b(?:due|deadline|meeting|finish|deliver|send|call|submit|review)\\b")
    private val NEXT_WEEK_REGEX = Regex("\\bnext week\\b")
    private val TIME_QUALIFIER_REGEX = Regex(
        "\\b(?:by|before|at)\\s+(noon|midnight|\\d{1,2}(?::\\d{2})?\\s*(?:am|pm|a\\.m\\.|p\\.m\\.))\\b",
        RegexOption.IGNORE_CASE
    )

    private val MONTH_MAP = mapOf(
        "jan" to Month.JANUARY, "january" to Month.JANUARY,
        "feb" to Month.FEBRUARY, "february" to Month.FEBRUARY,
        "mar" to Month.MARCH, "march" to Month.MARCH,
        "apr" to Month.APRIL, "april" to Month.APRIL,
        "may" to Month.MAY,
        "jun" to Month.JUNE, "june" to Month.JUNE,
        "jul" to Month.JULY, "july" to Month.JULY,
        "aug" to Month.AUGUST, "august" to Month.AUGUST,
        "sep" to Month.SEPTEMBER, "sept" to Month.SEPTEMBER, "september" to Month.SEPTEMBER,
        "oct" to Month.OCTOBER, "october" to Month.OCTOBER,
        "nov" to Month.NOVEMBER, "november" to Month.NOVEMBER,
        "dec" to Month.DECEMBER, "december" to Month.DECEMBER
    )

    private val DAY_OF_WEEK_MAP = mapOf(
        "monday" to DayOfWeek.MONDAY, "mon" to DayOfWeek.MONDAY,
        "tuesday" to DayOfWeek.TUESDAY, "tue" to DayOfWeek.TUESDAY, "tues" to DayOfWeek.TUESDAY,
        "wednesday" to DayOfWeek.WEDNESDAY, "wed" to DayOfWeek.WEDNESDAY,
        "thursday" to DayOfWeek.THURSDAY, "thu" to DayOfWeek.THURSDAY, "thur" to DayOfWeek.THURSDAY, "thurs" to DayOfWeek.THURSDAY,
        "friday" to DayOfWeek.FRIDAY, "fri" to DayOfWeek.FRIDAY,
        "saturday" to DayOfWeek.SATURDAY, "sat" to DayOfWeek.SATURDAY,
        "sunday" to DayOfWeek.SUNDAY, "sun" to DayOfWeek.SUNDAY
    )

    private val NUMBER_WORDS = mapOf(
        "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5,
        "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10,
        "fourteen" to 14, "thirty" to 30
    )

    fun summarize(
        recording: RecordingEntity,
        segments: List<SegmentEntity>,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): LocalSummaryResult {
        val nowMs = System.currentTimeMillis()
        val participants = segments.map { it.speakerLabel.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        if (segments.isEmpty()) {
            val emptySummary = MeetingSummaryEntity(
                recordingId = recording.id,
                overview = "No transcribed speech available to summarize yet.",
                keyPointsJson = "[]",
                decisionsJson = "[]",
                participantsCsv = participants.joinToString(", "),
                engineLabel = ENGINE_LABEL,
                generatedAtMs = nowMs
            )
            return LocalSummaryResult(emptySummary, emptyList(), emptyList(), emptyList(), participants)
        }

        val meetingDate = Instant.ofEpochMilli(recording.createdAtMs)
            .atZone(zoneId)
            .toLocalDate()

        // 1. Split segments into clean candidate sentences while keeping speaker & timestamp
        data class RawSentence(
            val index: Int,
            val speaker: String,
            val prevSpeaker: String?,
            val text: String,
            val timestampMs: Long
        )

        val rawSentences = mutableListOf<RawSentence>()
        var lastDistinctSpeaker: String? = null
        var prevSegSpeaker: String? = null

        segments.forEach { seg ->
            val spk = seg.speakerLabel.trim().ifEmpty { "Speaker 1" }
            if (prevSegSpeaker != null && !prevSegSpeaker.equals(spk, ignoreCase = true)) {
                lastDistinctSpeaker = prevSegSpeaker
            }
            val pieces = seg.originalText
                .replace(WHITESPACE_REGEX, " ")
                .trim()
                .split(SENTENCE_SPLIT_REGEX)
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            pieces.forEach { piece ->
                rawSentences += RawSentence(
                    index = rawSentences.size,
                    speaker = spk,
                    prevSpeaker = lastDistinctSpeaker,
                    text = piece,
                    timestampMs = seg.timestampMs
                )
            }
            prevSegSpeaker = spk
        }

        // 2. Extract action items with owner attribution and resolved deadlines
        val extractedActions = mutableListOf<ActionItemEntity>()
        val seenActionTokens = mutableListOf<Set<String>>()

        rawSentences.forEach { sent ->
            val clauses = splitIntoClauses(sent.text, participants)

            clauses.forEach { clause ->
                val action = extractActionFromClause(
                    recordingId = recording.id,
                    clause = clause,
                    speaker = sent.speaker,
                    prevSpeaker = sent.prevSpeaker,
                    participants = participants,
                    timestampMs = sent.timestampMs,
                    meetingDate = meetingDate
                ) ?: return@forEach

                val tokens = contentTokens(action.task)
                if (tokens.size < 2) return@forEach
                val isDuplicate = seenActionTokens.any { jaccard(it, tokens) >= 0.65 }
                if (!isDuplicate) {
                    seenActionTokens += tokens
                    extractedActions += action
                }
            }
        }

        // 3. Extract key decisions & agreements
        val decisions = mutableListOf<String>()
        val seenDecisionTokens = mutableListOf<Set<String>>()
        rawSentences.forEach { sent ->
            if (!DECISION_REGEX.containsMatchIn(sent.text)) return@forEach
            val cleaned = cleanSentence(sent.text)
            if (wordCount(cleaned) < 5) return@forEach
            val tokens = contentTokens(cleaned)
            if (seenDecisionTokens.none { jaccard(it, tokens) >= 0.6 }) {
                seenDecisionTokens += tokens
                decisions += cleaned
            }
        }
        val finalDecisions = decisions.take(5)

        // 4. Score sentences via TF-IDF + salience heuristics for Key Points & Overview
        val sentenceTokensList = rawSentences.map { contentTokens(it.text) }
        val docFreq = mutableMapOf<String, Int>()
        sentenceTokensList.forEach { set ->
            set.forEach { tok -> docFreq[tok] = (docFreq[tok] ?: 0) + 1 }
        }
        val totalSentences = rawSentences.size.coerceAtLeast(1)

        val scored = rawSentences.mapIndexedNotNull { idx, sent ->
            val cleaned = cleanSentence(sent.text)
            val words = wordCount(cleaned)
            if (words < 5) return@mapIndexedNotNull null
            val tokens = sentenceTokensList[idx]
            if (tokens.size < 2) return@mapIndexedNotNull null

            val tfidf = tokens.sumOf { tok ->
                val df = docFreq[tok] ?: 1
                1.0 + ln((totalSentences + 1.0) / (df + 0.5))
            } / (tokens.size.toDouble().coerceAtLeast(3.0))

            var boost = 1.0
            // Prefer informative medium-length statements over tiny fragments or rambling walls
            if (words in 8..32) boost += 0.25
            // Boost statements with concrete numbers, dates, prices, or deadlines
            if (DIGIT_REGEX.containsMatchIn(cleaned)) boost += 0.22
            if (extractDeadline(cleaned, meetingDate) != null) boost += 0.20
            if (DECISION_REGEX.containsMatchIn(cleaned)) boost += 0.30
            // Slight preference for opening context and closing wrap-up
            val posFrac = idx.toDouble() / totalSentences
            if (posFrac <= 0.15 || posFrac >= 0.85) boost += 0.12

            ScoredSentence(
                index = idx,
                speaker = sent.speaker,
                text = cleaned,
                timestampMs = sent.timestampMs,
                tokens = tokens,
                score = tfidf * boost
            )
        }

        val selected = mutableListOf<ScoredSentence>()
        for (candidate in scored.sortedByDescending { it.score }) {
            if (selected.size >= 5) break
            if (selected.none { jaccard(it.tokens, candidate.tokens) >= 0.52 }) {
                selected += candidate
            }
        }
        val chronologicalPoints = selected.sortedBy { it.index }
        val keyPoints = chronologicalPoints.map { pt ->
            if (participants.size > 1) "${pt.speaker}: ${pt.text}" else pt.text
        }

        // 5. Build crisp executive overview
        val overview = buildOverview(
            participants = participants,
            topSentences = chronologicalPoints.take(3).map { it.text },
            decisionCount = finalDecisions.size,
            actionCount = extractedActions.size,
            fallbackText = segments.joinToString(" ") { it.originalText }.trim().take(240)
        )

        val entity = MeetingSummaryEntity(
            recordingId = recording.id,
            overview = overview,
            keyPointsJson = encodeStringList(keyPoints),
            decisionsJson = encodeStringList(finalDecisions),
            participantsCsv = participants.joinToString(", "),
            engineLabel = ENGINE_LABEL,
            generatedAtMs = nowMs
        )

        return LocalSummaryResult(
            summary = entity,
            actionItems = extractedActions.take(15),
            keyPoints = keyPoints,
            decisions = finalDecisions,
            participants = participants
        )
    }

    private fun splitIntoClauses(sentence: String, participants: List<String>): List<String> {
        val rawParts = sentence.split(CLAUSE_SPLIT_REGEX)
            .map { it.trim().trimEnd(',', ';') }
            .filter { it.isNotEmpty() }
        if (rawParts.size <= 1) return rawParts.filter { it.length >= 8 }

        // Re-attach short vocative prefixes (e.g. "Jordan" / "Hey Jordan") to the following
        // delegation clause so named-owner attribution ("Jordan, can you...") is preserved.
        val merged = mutableListOf<String>()
        var i = 0
        while (i < rawParts.size) {
            val part = rawParts[i]
            val isShortVocative = i + 1 < rawParts.size &&
                wordCount(part) <= 3 &&
                detectNamedOwner(part, participants) != null
            if (isShortVocative) {
                merged += "$part, ${rawParts[i + 1]}"
                i += 2
            } else {
                merged += part
                i += 1
            }
        }
        return merged.filter { it.length >= 8 }
    }

    private fun extractActionFromClause(
        recordingId: String,
        clause: String,
        speaker: String,
        prevSpeaker: String?,
        participants: List<String>,
        timestampMs: Long,
        meetingDate: LocalDate
    ): ActionItemEntity? {
        val cleanedClause = cleanSentence(clause)
        if (wordCount(cleanedClause) < 4) return null

        val deadline = extractDeadline(cleanedClause, meetingDate)

        // Check explicit "Action item: ..." first
        EXPLICIT_ACTION_REGEX.find(cleanedClause)?.let { match ->
            val body = cleanTaskBody(match.groupValues[1])
            if (body.length >= 6) {
                val owner = detectNamedOwner(cleanedClause, participants) ?: speaker
                return ActionItemEntity(
                    recordingId = recordingId,
                    owner = owner,
                    task = body,
                    deadline = deadline?.display.orEmpty(),
                    deadlineIso = deadline?.isoDate,
                    completed = false,
                    sourceTimestampMs = timestampMs
                )
            }
        }

        // Check named participant delegation: "Alex, can you..." or "Alex will..."
        val namedOwner = detectNamedOwner(cleanedClause, participants)
        if (namedOwner != null && !namedOwner.equals(speaker, ignoreCase = true)) {
            val namedActionRegex = Regex(
                "\\b${Regex.escape(namedOwner)}[,\\s]+(?:will|needs to|has to|should|is going to|can you|could you|please)\\s+(.+)",
                RegexOption.IGNORE_CASE
            )
            namedActionRegex.find(cleanedClause)?.let { match ->
                val body = cleanTaskBody(match.groupValues[1])
                if (hasActionVerb(body) && body.length >= 6) {
                    return ActionItemEntity(
                        recordingId = recordingId,
                        owner = namedOwner,
                        task = body,
                        deadline = deadline?.display.orEmpty(),
                        deadlineIso = deadline?.isoDate,
                        completed = false,
                        sourceTimestampMs = timestampMs
                    )
                }
            }
        }

        // Check 2nd-person delegation ("can you send...", "you'll handle...", "please email...")
        SECOND_PERSON_DELEGATE_REGEX.find(cleanedClause)?.let { match ->
            val body = cleanTaskBody(match.groupValues[1])
            if (hasActionVerb(body) && body.length >= 6) {
                val otherParty = namedOwner
                    ?: resolveOtherParty(speaker, prevSpeaker, participants)
                return ActionItemEntity(
                    recordingId = recordingId,
                    owner = otherParty,
                    task = body,
                    deadline = deadline?.display.orEmpty(),
                    deadlineIso = deadline?.isoDate,
                    completed = false,
                    sourceTimestampMs = timestampMs
                )
            }
        }

        // Check 1st-person commitment ("I'll send...", "I need to review...", "let me check...")
        FIRST_PERSON_COMMIT_REGEX.find(cleanedClause)?.let { match ->
            val body = cleanTaskBody(match.groupValues[1])
            if (hasActionVerb(body) && body.length >= 6) {
                return ActionItemEntity(
                    recordingId = recordingId,
                    owner = speaker,
                    task = body,
                    deadline = deadline?.display.orEmpty(),
                    deadlineIso = deadline?.isoDate,
                    completed = false,
                    sourceTimestampMs = timestampMs
                )
            }
        }

        // Check joint / team action ("we need to...", "let's schedule...")
        JOINT_COMMIT_REGEX.find(cleanedClause)?.let { match ->
            val body = cleanTaskBody(match.groupValues[1])
            if (hasActionVerb(body) && body.length >= 6) {
                val jointOwner = when (participants.size) {
                    0 -> speaker
                    1 -> participants[0]
                    2 -> "${participants[0]} & ${participants[1]}"
                    else -> "All Parties"
                }
                return ActionItemEntity(
                    recordingId = recordingId,
                    owner = jointOwner,
                    task = body,
                    deadline = deadline?.display.orEmpty(),
                    deadlineIso = deadline?.isoDate,
                    completed = false,
                    sourceTimestampMs = timestampMs
                )
            }
        }

        // Fallback: if an explicit deadline is mentioned alongside an action verb (e.g. "Submit the permit by Friday")
        if (deadline != null && hasActionVerb(cleanedClause) && !cleanedClause.endsWith("?")) {
            val owner = namedOwner ?: speaker
            val body = cleanTaskBody(cleanedClause)
            if (body.length >= 8) {
                return ActionItemEntity(
                    recordingId = recordingId,
                    owner = owner,
                    task = body,
                    deadline = deadline.display,
                    deadlineIso = deadline.isoDate,
                    completed = false,
                    sourceTimestampMs = timestampMs
                )
            }
        }

        return null
    }

    /**
     * Resolves explicit and relative deadlines anchored to the recording's calendar date.
     */
    fun extractDeadline(text: String, meetingDate: LocalDate): ExtractedDeadline? {
        val lower = text.lowercase(Locale.US)
        val timeQualifier = extractTimeQualifier(text)

        fun formatWithDate(date: LocalDate, label: String? = null): ExtractedDeadline {
            val base = DISPLAY_DATE_FMT.format(date)
            val full = buildString {
                if (!label.isNullOrBlank()) {
                    append(label).append(" (").append(base).append(")")
                } else {
                    append(base)
                }
                if (!timeQualifier.isNullOrBlank()) {
                    append(" · ").append(timeQualifier)
                }
            }
            return ExtractedDeadline(display = full, isoDate = ISO_DATE_FMT.format(date))
        }

        // 1. Explicit ISO date: 2026-12-30
        ISO_DATE_REGEX.find(lower)?.let { m ->
            val date = runCatching {
                LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
            }.getOrNull()
            if (date != null) return formatWithDate(date)
        }

        // 2. Month + day: "Jan 15", "January 15th", "by Dec 30"
        MONTH_DAY_REGEX.find(lower)?.let { m ->
            val month = MONTH_MAP[m.groupValues[1]]
            val day = m.groupValues[2].toIntOrNull()
            val explicitYear = m.groupValues[3].toIntOrNull()
            if (month != null && day != null && day in 1..31) {
                val baseYear = explicitYear ?: meetingDate.year
                val candidate = runCatching { LocalDate.of(baseYear, month, day) }.getOrNull()
                if (candidate != null) {
                    val resolved = if (explicitYear == null && candidate.isBefore(meetingDate.minusDays(7))) {
                        runCatching { LocalDate.of(baseYear + 1, month, day) }.getOrDefault(candidate)
                    } else {
                        candidate
                    }
                    return formatWithDate(resolved)
                }
            }
        }

        // 3. Slash date: "by 1/15" or "on 12/30/2026"
        SLASH_DATE_REGEX.find(lower)?.let { m ->
            val month = m.groupValues[1].toInt()
            val day = m.groupValues[2].toInt()
            val yrRaw = m.groupValues[3]
            val year = when (yrRaw.length) {
                4 -> yrRaw.toInt()
                2 -> 2000 + yrRaw.toInt()
                else -> meetingDate.year
            }
            val candidate = runCatching { LocalDate.of(year, month, day) }.getOrNull()
            if (candidate != null) {
                val resolved = if (yrRaw.isEmpty() && candidate.isBefore(meetingDate.minusDays(7))) {
                    runCatching { LocalDate.of(year + 1, month, day) }.getOrDefault(candidate)
                } else candidate
                return formatWithDate(resolved)
            }
        }

        // 4. Relative day offsets: "in 3 days", "in two weeks"
        RELATIVE_OFFSET_REGEX.find(lower)?.let { m ->
            val count = m.groupValues[1].toIntOrNull() ?: NUMBER_WORDS[m.groupValues[1]] ?: return@let
            val unit = m.groupValues[2]
            val resolved = if (unit.startsWith("week")) {
                meetingDate.plusWeeks(count.toLong())
            } else {
                meetingDate.plusDays(count.toLong())
            }
            return formatWithDate(resolved)
        }

        // 5. Today / EOD / Tonight
        if (TODAY_REGEX.containsMatchIn(lower)) {
            val label = if (EOD_REGEX.containsMatchIn(lower)) "EOD" else "Today"
            return formatWithDate(meetingDate, label)
        }

        // 6. Tomorrow
        if (TOMORROW_REGEX.containsMatchIn(lower)) {
            return formatWithDate(meetingDate.plusDays(1), "Tomorrow")
        }

        // 7. End of week / EOW
        if (EOW_REGEX.containsMatchIn(lower)) {
            val friday = if (meetingDate.dayOfWeek.value <= DayOfWeek.FRIDAY.value) {
                meetingDate.with(TemporalAdjusters.nextOrSame(DayOfWeek.FRIDAY))
            } else {
                meetingDate.with(TemporalAdjusters.next(DayOfWeek.FRIDAY))
            }
            return formatWithDate(friday, "End of Week")
        }

        // 8. End of month / EOM
        if (EOM_REGEX.containsMatchIn(lower)) {
            val eom = meetingDate.with(TemporalAdjusters.lastDayOfMonth())
            return formatWithDate(eom, "End of Month")
        }

        // 9. Weekday references: "by Friday", "next Monday", "this Thursday"
        WEEKDAY_REGEX.find(lower)?.let { m ->
            val qualifier = m.groupValues[1]
            val dayName = m.groupValues[2]
            // Require either a temporal qualifier OR deadline context to avoid false hits
            if (qualifier.isEmpty() && !WEEKDAY_CONTEXT_REGEX.containsMatchIn(lower)) {
                return@let
            }
            val dow = DAY_OF_WEEK_MAP[dayName] ?: return@let
            val nextSame = meetingDate.with(TemporalAdjusters.next(dow))
            val resolved = if (qualifier == "next") {
                // "next Monday" when today is earlier in the week usually means the following week's Monday
                val daysAhead = java.time.temporal.ChronoUnit.DAYS.between(meetingDate, nextSame)
                if (daysAhead <= 3 && dow.value > meetingDate.dayOfWeek.value) nextSame.plusWeeks(1) else nextSame
            } else {
                nextSame
            }
            return formatWithDate(resolved)
        }

        // 10. "next week"
        if (NEXT_WEEK_REGEX.containsMatchIn(lower)) {
            val nextMon = meetingDate.with(TemporalAdjusters.next(DayOfWeek.MONDAY))
            return formatWithDate(nextMon, "Next Week")
        }

        // 11. Time-only deadline ("by 5pm", "before noon")
        if (!timeQualifier.isNullOrBlank()) {
            return ExtractedDeadline(display = timeQualifier, isoDate = ISO_DATE_FMT.format(meetingDate))
        }

        return null
    }

    private fun extractTimeQualifier(text: String): String? {
        TIME_QUALIFIER_REGEX.find(text)?.let { m ->
            val raw = m.groupValues[1].uppercase(Locale.US).replace(".", "").replace(WHITESPACE_REGEX, " ")
            return "By $raw"
        }
        return null
    }

    private fun detectNamedOwner(clause: String, participants: List<String>): String? {
        val lower = clause.lowercase(Locale.US)
        for (p in participants) {
            if (p.startsWith("Speaker ", ignoreCase = true)) continue
            val firstWord = p.substringBefore(' ').trim()
            if (firstWord.length < 2) continue
            val regex = Regex("\\b${Regex.escape(firstWord.lowercase(Locale.US))}\\b")
            if (regex.containsMatchIn(lower)) return p
        }
        return null
    }

    private fun resolveOtherParty(
        currentSpeaker: String,
        prevSpeaker: String?,
        participants: List<String>
    ): String {
        if (participants.size == 2) {
            return participants.firstOrNull { !it.equals(currentSpeaker, ignoreCase = true) } ?: "Other Party"
        }
        if (!prevSpeaker.isNullOrBlank() && !prevSpeaker.equals(currentSpeaker, ignoreCase = true)) {
            return prevSpeaker
        }
        return participants.firstOrNull { !it.equals(currentSpeaker, ignoreCase = true) } ?: "Other Party"
    }

    private fun hasActionVerb(text: String): Boolean {
        val words = text.lowercase(Locale.US)
            .split(NON_ALPHA_REGEX)
            .filter { it.length >= 2 }
        return words.any { it in ACTION_VERBS }
    }

    private fun cleanSentence(raw: String): String {
        val stripped = raw.replace(WHITESPACE_REGEX, " ")
            .trim()
            .replace(LEADING_FILLER_REGEX, "")
            .trim()
        if (stripped.isEmpty()) return ""
        return stripped.replaceFirstChar { it.uppercaseChar() }
    }

    private fun cleanTaskBody(raw: String): String {
        val cleaned = raw
            .replace(WHITESPACE_REGEX, " ")
            .trim()
            .replace(LEADING_TASK_FILLER_REGEX, "")
            .trimEnd('.', '?', '!', ',', ';')
            .trim()
            .take(160)
        if (cleaned.isEmpty()) return ""
        return cleaned.replaceFirstChar { it.uppercaseChar() }
    }

    private fun buildOverview(
        participants: List<String>,
        topSentences: List<String>,
        decisionCount: Int,
        actionCount: Int,
        fallbackText: String
    ): String {
        val sb = StringBuilder()
        if (participants.isNotEmpty()) {
            sb.append("Discussion with ${participants.joinToString(", ")}. ")
        }
        if (topSentences.isNotEmpty()) {
            sb.append(topSentences.joinToString(" ") { ensurePeriod(it) })
        } else if (fallbackText.isNotBlank()) {
            sb.append(ensurePeriod(fallbackText))
        }
        if (actionCount > 0 || decisionCount > 0) {
            val parts = mutableListOf<String>()
            if (decisionCount > 0) parts += "$decisionCount decision${if (decisionCount == 1) "" else "s"}"
            if (actionCount > 0) parts += "$actionCount action item${if (actionCount == 1) "" else "s"}"
            sb.append(" Captured ${parts.joinToString(" and ")}.")
        }
        return sb.toString().trim()
    }

    private fun ensurePeriod(s: String): String {
        val t = s.trim()
        if (t.isEmpty()) return t
        return if (t.last() in charArrayOf('.', '!', '?')) t else "$t."
    }

    private fun wordCount(text: String): Int =
        text.trim().split(WHITESPACE_REGEX).count { it.isNotEmpty() }

    private fun contentTokens(text: String): Set<String> =
        text.lowercase(Locale.US)
            .split(NON_ALNUM_REGEX)
            .filter { it.length >= 3 && it !in STOP_WORDS }
            .toSet()

    private fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val inter = a.count { it in b }
        val union = a.size + b.size - inter
        return if (union <= 0) 0.0 else inter.toDouble() / union.toDouble()
    }

    fun encodeStringList(items: List<String>): String {
        val arr = JSONArray()
        items.forEach { arr.put(it) }
        return arr.toString()
    }

    fun parseStringList(json: String?): List<String> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i, "").trim()
                    if (v.isNotEmpty()) add(v)
                }
            }
        }.getOrDefault(emptyList())
    }
}
