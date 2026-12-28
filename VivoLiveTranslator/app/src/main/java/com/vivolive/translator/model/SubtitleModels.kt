package com.vivolive.translator.model

import java.util.Locale

data class SubtitleCue(
    val id: String,
    val startMs: Long,
    val endMs: Long,
    val textAr: String,
    val sourceText: String = "",
    val detectedLang: String = ""
)

data class TranslationStatus(
    val message: String,
    val detectedLanguage: String = "",
    val bufferedUntilMs: Long = 0L,
    val isProcessing: Boolean = false,
    val isError: Boolean = false
)

class SubtitleTimelineStore {

    private val lock = Any()
    private val cues = mutableListOf<SubtitleCue>()

    fun replaceRange(rangeStartMs: Long, rangeEndMs: Long, newCues: List<SubtitleCue>) {
        synchronized(lock) {
            cues.removeAll { cue ->
                val mid = (cue.startMs + cue.endMs) / 2L
                mid in rangeStartMs until rangeEndMs
            }
            cues.addAll(newCues.filter { it.textAr.isNotBlank() && it.endMs > it.startMs })
            cues.sortBy { it.startMs }
        }
    }

    fun getActiveCues(positionMs: Long): List<SubtitleCue> {
        synchronized(lock) {
            return cues.filter { positionMs in it.startMs..it.endMs }
        }
    }

    fun getRecentContextBefore(timeMs: Long, limit: Int = 2): List<String> {
        synchronized(lock) {
            return cues
                .asSequence()
                .filter { it.endMs <= timeMs + 500L }
                .takeLast(limit)
                .map { it.sourceText.ifBlank { it.textAr } }
                .toList()
        }
    }

    fun getAllSorted(): List<SubtitleCue> {
        synchronized(lock) {
            return cues.toList()
        }
    }

    fun clear() {
        synchronized(lock) {
            cues.clear()
        }
    }

    fun exportSrt(): String {
        val snapshot = getAllSorted()
        if (snapshot.isEmpty()) return ""
        val sb = StringBuilder()
        snapshot.forEachIndexed { index, cue ->
            sb.append(index + 1).append('\n')
            sb.append(formatSrtTime(cue.startMs))
                .append(" --> ")
                .append(formatSrtTime(cue.endMs))
                .append('\n')
            sb.append(cue.textAr.trim()).append("\n\n")
        }
        return sb.toString()
    }

    private fun formatSrtTime(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val hours = safe / 3_600_000L
        val minutes = (safe % 3_600_000L) / 60_000L
        val seconds = (safe % 60_000L) / 1_000L
        val millis = safe % 1_000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, minutes, seconds, millis)
    }
}