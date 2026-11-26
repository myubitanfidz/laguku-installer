package com.laguku.installer.lyrics

import java.util.Locale

data class WordToken(
    val timestampMs: Long,
    val text: String
)

data class LyricLineInput(
    val timestampMs: Long,
    val originalText: String,
    val wordTokens: List<WordToken> = emptyList(),
    val romanization: String? = null,
    val translationId: String? = null
)

data class LyricMetadata(
    val title: String,
    val artist: String,
    val album: String,
    val by: String = DEFAULT_CREATOR
) {
    companion object {
        const val DEFAULT_CREATOR = "Laguku Music Installer"
    }
}

data class SyncedLyricLine(
    val timestampMs: Long,
    val text: String
)

/**
 * Builds synchronized 3-layer lyrics (original with optional word tokens,
 * non-Latin-only romanization, and Indonesian translation) for `.lrc` and ID3v2 `SYLT`.
 */
object ThreeLayerLyricFormatter {

    fun formatTimestamp(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val totalCentis = clamped / 10L
        val centis = (totalCentis % 100L).toInt()
        val totalSeconds = totalCentis / 100L
        val seconds = (totalSeconds % 60L).toInt()
        val minutes = (totalSeconds / 60L).toInt()
        return String.format(Locale.US, "%02d:%02d.%02d", minutes, seconds, centis)
    }

    /**
     * Returns true when [text] contains Hangul, Hiragana/Katakana, Hanzi/Kanji, Cyrillic, or Arabic script.
     */
    fun containsNonLatinScript(text: String): Boolean {
        for (i in text.indices) {
            val code = text[i].code
            if (isNonLatinCodePoint(code)) {
                return true
            }
        }
        return false
    }

    private fun isNonLatinCodePoint(cp: Int): Boolean {
        return cp in 0xAC00..0xD7AF || // Hangul Syllables
            cp in 0x1100..0x11FF || // Hangul Jamo
            cp in 0x3130..0x318F || // Hangul Compatibility Jamo
            cp in 0x3040..0x309F || // Hiragana
            cp in 0x30A0..0x30FF || // Katakana
            cp in 0x31F0..0x31FF || // Katakana Phonetic Extensions
            cp in 0x4E00..0x9FFF || // CJK Unified Ideographs
            cp in 0x3400..0x4DBF || // CJK Extension A
            cp in 0x0400..0x04FF || // Cyrillic
            cp in 0x0500..0x052F || // Cyrillic Supplement
            cp in 0x0600..0x06FF || // Arabic
            cp in 0x0750..0x077F    // Arabic Supplement
    }

    fun formatLrc(
        metadata: LyricMetadata,
        lines: List<LyricLineInput>,
        romanizer: ((String) -> String?)? = null
    ): String {
        val sb = StringBuilder()
        sb.append("[ti:").append(sanitizeHeader(metadata.title)).append("]\n")
        sb.append("[ar:").append(sanitizeHeader(metadata.artist)).append("]\n")
        sb.append("[al:").append(sanitizeHeader(metadata.album)).append("]\n")
        sb.append("[by:").append(sanitizeHeader(metadata.by)).append("]\n")

        val syncedLines = toSyncedLyricLines(lines, romanizer)
        if (syncedLines.isNotEmpty()) {
            sb.append('\n')
            for (entry in syncedLines) {
                sb.append('[').append(formatTimestamp(entry.timestampMs)).append("] ")
                sb.append(entry.text).append('\n')
            }
        }
        return sb.toString().trimEnd('\n')
    }

    fun toSyncedLyricLines(
        lines: List<LyricLineInput>,
        romanizer: ((String) -> String?)? = null
    ): List<SyncedLyricLine> {
        val result = ArrayList<SyncedLyricLine>(lines.size * 3)
        val sorted = lines.sortedBy { it.timestampMs }

        for (line in sorted) {
            val ts = line.timestampMs.coerceAtLeast(0L)
            val layer1Text = buildLayer1Text(line)
            if (layer1Text.isBlank()) continue

            result.add(SyncedLyricLine(ts, layer1Text))

            val plainSource = if (line.originalText.isNotBlank()) {
                line.originalText
            } else {
                line.wordTokens.joinToString(" ") { it.text }
            }

            if (containsNonLatinScript(plainSource)) {
                val rom = line.romanization?.trim()?.takeIf { it.isNotEmpty() }
                    ?: romanizer?.invoke(plainSource)?.trim()?.takeIf { it.isNotEmpty() }
                if (rom != null) {
                    result.add(SyncedLyricLine(ts, rom))
                }
            }

            val trans = line.translationId?.trim()?.takeIf { it.isNotEmpty() }
            if (trans != null) {
                result.add(SyncedLyricLine(ts, trans))
            }
        }
        return result
    }

    private fun buildLayer1Text(line: LyricLineInput): String {
        if (line.wordTokens.isEmpty()) {
            return line.originalText.trim()
        }
        return line.wordTokens.joinToString(" ") { token ->
            "<${formatTimestamp(token.timestampMs)}> ${token.text.trim()}"
        }.trim()
    }

    private fun sanitizeHeader(value: String): String {
        return value.replace("\r", "").replace("\n", " ").replace("]", "").trim()
    }
}
