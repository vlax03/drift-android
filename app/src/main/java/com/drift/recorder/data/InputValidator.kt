package com.drift.recorder.data

import java.net.URI
import java.util.Locale

/**
 * Pure-Kotlin input validation and sanitization rules shared across UI, database writes,
 * cloud sync webhooks, and CSV exports.
 */
object InputValidator {

    const val MAX_TITLE_LENGTH = 80
    const val MAX_TAG_LENGTH = 32
    const val MAX_SPEAKER_LENGTH = 40
    const val DEFAULT_TAG_COLOR_HEX = "#3B82F6"

    private val CONTROL_CHARS = Regex("[\\p{Cntrl}\\r\\n\\t]+")
    private val MULTI_SPACE = Regex("\\s{2,}")
    private val HEX_COLOR_REGEX = Regex("^#[0-9A-Fa-f]{6}$")

    fun cleanSingleLine(raw: String): String =
        raw.replace(CONTROL_CHARS, " ")
            .replace(MULTI_SPACE, " ")
            .trim()

    fun sanitizeTitle(raw: String, fallback: String): String {
        val cleaned = cleanSingleLine(raw)
        if (cleaned.isEmpty()) return cleanSingleLine(fallback).ifEmpty { "Untitled" }.take(MAX_TITLE_LENGTH)
        return cleaned.take(MAX_TITLE_LENGTH)
    }

    fun validateTitleError(raw: String): String? {
        val cleaned = cleanSingleLine(raw)
        return when {
            cleaned.isEmpty() -> "Title cannot be empty"
            cleaned.length > MAX_TITLE_LENGTH -> "Max $MAX_TITLE_LENGTH characters"
            else -> null
        }
    }

    fun sanitizeTag(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = cleanSingleLine(raw)
        return cleaned.takeIf { it.isNotEmpty() }?.take(MAX_TAG_LENGTH)
    }

    fun validateTagError(raw: String): String? {
        val cleaned = cleanSingleLine(raw)
        return if (cleaned.length > MAX_TAG_LENGTH) "Max $MAX_TAG_LENGTH characters" else null
    }

    fun sanitizeSpeakerName(raw: String, fallback: String): String {
        val cleaned = cleanSingleLine(raw)
        if (cleaned.isEmpty()) return cleanSingleLine(fallback).ifEmpty { "Speaker 1" }.take(MAX_SPEAKER_LENGTH)
        return cleaned.take(MAX_SPEAKER_LENGTH)
    }

    fun validateSpeakerError(raw: String): String? {
        val cleaned = cleanSingleLine(raw)
        return when {
            cleaned.isEmpty() -> "Speaker name cannot be empty"
            cleaned.length > MAX_SPEAKER_LENGTH -> "Max $MAX_SPEAKER_LENGTH characters"
            else -> null
        }
    }

    fun normalizeTagColorHex(hex: String?, defaultHex: String = DEFAULT_TAG_COLOR_HEX): String {
        val trimmed = hex?.trim().orEmpty()
        return if (HEX_COLOR_REGEX.matches(trimmed)) {
            trimmed.uppercase(Locale.US)
        } else {
            defaultHex.uppercase(Locale.US)
        }
    }

    /**
     * Strict HTTPS webhook URL check:
     * - Must use `https` scheme
     * - Must contain no whitespace or control characters
     * - Must have a valid non-empty host containing a dot (no localhost/bare paths)
     * - Must not embed userinfo credentials (`user:pass@host`)
     */
    fun isValidHttpsWebhookUrl(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.code < 32 }) return false
        return runCatching {
            val uri = URI(trimmed)
            val schemeOk = uri.scheme?.equals("https", ignoreCase = true) == true
            val host = uri.host?.trim().orEmpty()
            val hostOk = host.isNotEmpty() &&
                host.contains('.') &&
                !host.startsWith('.') &&
                !host.endsWith('.') &&
                !host.contains("..")
            val noCredentials = uri.rawUserInfo.isNullOrEmpty()
            schemeOk && hostOk && noCredentials
        }.getOrDefault(false)
    }

    fun validateWebhookError(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return if (isValidHttpsWebhookUrl(trimmed)) null else "Enter a valid https:// URL"
    }

    private val SAFE_FILENAME_INVALID = Regex("[^A-Za-z0-9._-]")
    private val MULTI_UNDERSCORE = Regex("_+")

    fun safeExportFilename(title: String): String {
        val cleaned = title
            .replace(SAFE_FILENAME_INVALID, "_")
            .replace(MULTI_UNDERSCORE, "_")
            .trim('_', '.')
            .take(64)
            .trim('_', '.')
        return cleaned.ifBlank { "drift_transcript" }
    }
}
