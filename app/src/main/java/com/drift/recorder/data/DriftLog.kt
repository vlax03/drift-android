package com.drift.recorder.data

import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Privacy-safe, zero-dependency structured diagnostic logger for Drift.
 *
 * - Emits to Android Logcat (`Drift/<category>`) while staying safe on pure-JVM unit tests.
 * - Keeps a bounded in-memory ring buffer of the latest [MAX_ENTRIES] operational events so
 *   users can copy a diagnostic trace from Settings -> More Options -> Developer Info without ADB.
 * - Privacy rule: callers must ONLY log numeric metrics, short IDs, states, timings, and error
 *   types—never transcript text, speaker names, email addresses, or OAuth tokens.
 */
object DriftLog {

    const val MAX_ENTRIES = 250
    private const val TAG_PREFIX = "Drift"

    private val lock = Any()
    private val ring = ArrayDeque<String>(MAX_ENTRIES)

    fun i(category: String, message: String) {
        record("I", category, message, null)
        runCatching { Log.i("$TAG_PREFIX/$category", message) }
    }

    fun w(category: String, message: String, err: Throwable? = null) {
        record("W", category, message, err)
        runCatching {
            if (err != null) Log.w("$TAG_PREFIX/$category", message, err)
            else Log.w("$TAG_PREFIX/$category", message)
        }
    }

    fun e(category: String, message: String, err: Throwable? = null) {
        record("E", category, message, err)
        runCatching {
            if (err != null) Log.e("$TAG_PREFIX/$category", message, err)
            else Log.e("$TAG_PREFIX/$category", message)
        }
    }

    /** Returns an abbreviated recording/session identifier safe for logs. */
    fun shortId(id: String?): String =
        id?.trim()?.take(8)?.ifEmpty { "none" } ?: "none"

    fun entryCount(): Int = synchronized(lock) { ring.size }

    fun snapshot(): List<String> = synchronized(lock) { ring.toList() }

    fun dumpText(): String {
        val lines = snapshot()
        if (lines.isEmpty()) return "Drift Diagnostics Log (no events recorded yet)"
        return buildString {
            appendLine("=== Drift Diagnostics Log (${lines.size} events) ===")
            lines.forEach { appendLine(it) }
        }.trimEnd()
    }

    internal fun clear() {
        synchronized(lock) { ring.clear() }
    }

    private fun record(level: String, category: String, message: String, err: Throwable?) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val errSuffix = err?.let { " | ${it::class.java.simpleName}: ${it.message.orEmpty().take(120)}" }.orEmpty()
        val line = "[$ts] [$level/$category] $message$errSuffix"
        synchronized(lock) {
            if (ring.size >= MAX_ENTRIES) {
                ring.removeFirst()
            }
            ring.addLast(line)
        }
    }
}
