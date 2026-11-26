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
        interpolateWordTimestamps: Boolean = false,
        romanizer: ((String) -> String?)? = null
    ): String {
        val sb = StringBuilder()
        sb.append("[ti:").append(sanitizeHeader(metadata.title)).append("]\n")
        sb.append("[ar:").append(sanitizeHeader(metadata.artist)).append("]\n")
        sb.append("[al:").append(sanitizeHeader(metadata.album)).append("]\n")
        sb.append("[by:").append(sanitizeHeader(metadata.by)).append("]\n")

        val syncedLines = toSyncedLyricLines(lines, interpolateWordTimestamps, romanizer)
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
        interpolateWordTimestamps: Boolean = false,
        romanizer: ((String) -> String?)? = null
    ): List<SyncedLyricLine> {
        val prepared = if (interpolateWordTimestamps) {
            interpolateWordTokens(lines)
        } else {
            lines.sortedBy { it.timestampMs }
        }
        val result = ArrayList<SyncedLyricLine>(prepared.size * 3)

        for (line in prepared) {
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

    /**
     * Proportionally estimates `<mm:ss.xx>` word timestamps by character length between each line
     * and the following line when explicit [LyricLineInput.wordTokens] are absent.
     */
    fun interpolateWordTokens(
        lines: List<LyricLineInput>,
        defaultLastLineDurationMs: Long = 4_000L
    ): List<LyricLineInput> {
        val sorted = lines.sortedBy { it.timestampMs }
        return sorted.mapIndexed { index, line ->
            if (line.wordTokens.isNotEmpty()) return@mapIndexed line
            val clean = line.originalText.trim()
            if (clean.isEmpty()) return@mapIndexed line

            val words = clean.split(Regex("""\s+""")).filter { it.isNotEmpty() }
            if (words.isEmpty()) return@mapIndexed line

            val startMs = line.timestampMs.coerceAtLeast(0L)
            val durationMs = if (index < sorted.lastIndex) {
                (sorted[index + 1].timestampMs.coerceAtLeast(startMs) - startMs)
                    .coerceIn(500L, 12_000L)
            } else {
                defaultLastLineDurationMs.coerceAtLeast(500L)
            }

            val totalChars = words.sumOf { it.length.coerceAtLeast(1) }.coerceAtLeast(1)
            var consumedChars = 0
            val tokens = words.map { word ->
                val wordTs = startMs + (consumedChars.toLong() * durationMs) / totalChars.toLong()
                consumedChars += word.length.coerceAtLeast(1)
                WordToken(wordTs, word)
            }
            line.copy(wordTokens = tokens)
        }
    }

    /**
     * Generates W3C TTML XML with word-level `<span>` timings, non-Latin-only romanization
     * (`ttm:role="x-roman"`), and Indonesian translation (`ttm:role="x-translation"`).
     */
    fun formatToTtml(
        metadata: LyricMetadata,
        lines: List<LyricLineInput>,
        romanizer: ((String) -> String?)? = null,
        defaultLastLineDurationMs: Long = 4_000L
    ): String {
        val prepared = interpolateWordTokens(lines, defaultLastLineDurationMs)
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<tt xmlns=\"http://www.w3.org/ns/ttml\" ")
        sb.append("xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\" ")
        sb.append("xmlns:itunes=\"http://music.apple.com/lyric-ttml-internal\" ")
        sb.append("xml:lang=\"und\">\n")
        sb.append("  <head>\n")
        sb.append("    <metadata>\n")
        sb.append("      <ttm:title>").append(escapeXml(metadata.title)).append("</ttm:title>\n")
        sb.append("      <ttm:agent type=\"person\" xml:id=\"v1\">")
        sb.append("<ttm:name type=\"full\">").append(escapeXml(metadata.artist)).append("</ttm:name>")
        sb.append("</ttm:agent>\n")
        sb.append("      <ttm:desc>").append(escapeXml("${metadata.album} • ${metadata.by}")).append("</ttm:desc>\n")
        sb.append("    </metadata>\n")
        sb.append("  </head>\n")
        sb.append("  <body>\n")
        sb.append("    <div>\n")

        for (i in prepared.indices) {
            val line = prepared[i]
            val lineStartMs = line.timestampMs.coerceAtLeast(0L)
            val lineEndMs = if (i < prepared.lastIndex) {
                prepared[i + 1].timestampMs.coerceAtLeast(lineStartMs + 500L)
            } else {
                lineStartMs + defaultLastLineDurationMs.coerceAtLeast(500L)
            }
            val tokens = line.wordTokens
            val plainSource = line.originalText.trim().ifEmpty {
                tokens.joinToString(" ") { it.text }
            }
            if (plainSource.isBlank()) continue

            sb.append("      <p begin=\"").append(formatTtmlTime(lineStartMs))
            sb.append("\" end=\"").append(formatTtmlTime(lineEndMs))
            sb.append("\" ttm:agent=\"v1\">\n")

            if (tokens.isNotEmpty()) {
                sb.append("        ")
                for (w in tokens.indices) {
                    val token = tokens[w]
                    val wStart = token.timestampMs.coerceIn(lineStartMs, lineEndMs)
                    val wEnd = if (w < tokens.lastIndex) {
                        tokens[w + 1].timestampMs.coerceIn(wStart + 1L, lineEndMs)
                    } else {
                        lineEndMs
                    }
                    sb.append("<span begin=\"").append(formatTtmlTime(wStart))
                    sb.append("\" end=\"").append(formatTtmlTime(wEnd)).append("\">")
                    sb.append(escapeXml(token.text)).append("</span>")
                    if (w < tokens.lastIndex) sb.append(' ')
                }
                sb.append('\n')
            } else {
                sb.append("        ").append(escapeXml(plainSource)).append('\n')
            }

            if (containsNonLatinScript(plainSource)) {
                val rom = line.romanization?.trim()?.takeIf { it.isNotEmpty() }
                    ?: romanizer?.invoke(plainSource)?.trim()?.takeIf { it.isNotEmpty() }
                if (rom != null) {
                    sb.append("        <span ttm:role=\"x-roman\">")
                    sb.append(escapeXml(rom)).append("</span>\n")
                }
            }

            val trans = line.translationId?.trim()?.takeIf { it.isNotEmpty() }
            if (trans != null) {
                sb.append("        <span ttm:role=\"x-translation\" xml:lang=\"id\">")
                sb.append(escapeXml(trans)).append("</span>\n")
            }

            sb.append("      </p>\n")
        }

        sb.append("    </div>\n")
        sb.append("  </body>\n")
        sb.append("</tt>")
        return sb.toString()
    }

    fun formatTtmlTime(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val millis = (clamped % 1000L).toInt()
        val totalSeconds = clamped / 1000L
        val seconds = (totalSeconds % 60L).toInt()
        val totalMinutes = totalSeconds / 60L
        val minutes = (totalMinutes % 60L).toInt()
        val hours = (totalMinutes / 60L).toInt()
        return String.format(Locale.US, "%02d:%02d:%02d.%03d", hours, minutes, seconds, millis)
    }

    private fun escapeXml(value: String): String {
        return value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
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
