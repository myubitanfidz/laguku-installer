package com.laguku.installer.lyrics

import org.json.JSONArray
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Lightweight line-by-line and batched Indonesian lyric translator with safe `null`
 * fallback when offline or rate-limited so installation never aborts.
 */
class LyricTranslator(
    private val httpGet: (String) -> HttpTextResponse = LyricFetcher::defaultHttpGet
) {

    fun translateLineToIndonesian(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null

        return runCatching {
            val encoded = URLEncoder.encode(trimmed, StandardCharsets.UTF_8.name())
            val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=id&dt=t&q=$encoded"
            val response = httpGet(url)
            if (response.statusCode !in 200..299 || response.body.isBlank()) return@runCatching null

            val translated = parseTranslateResponse(response.body)?.trim().orEmpty()
            if (translated.isEmpty() || translated.equals(trimmed, ignoreCase = true)) {
                null
            } else {
                translated
            }
        }.getOrNull()
    }

    fun translateLinesToIndonesian(lines: List<LyricLineInput>): List<LyricLineInput> {
        if (lines.isEmpty()) return lines

        val translatedByIndex = HashMap<Int, String>()
        val pendingIndices = ArrayList<Int>()
        for (i in lines.indices) {
            val line = lines[i]
            if (line.translationId.isNullOrBlank() && line.originalText.isNotBlank()) {
                pendingIndices.add(i)
            }
        }

        if (pendingIndices.isEmpty()) return lines

        // Batch lines in <= 1400 char chunks separated by newline to minimize HTTP calls
        var cursor = 0
        while (cursor < pendingIndices.size) {
            val batchIndices = ArrayList<Int>()
            var charCount = 0
            while (cursor < pendingIndices.size) {
                val idx = pendingIndices[cursor]
                val text = lines[idx].originalText.trim().replace("\n", " ")
                val nextCost = if (batchIndices.isEmpty()) text.length else text.length + 1
                if (batchIndices.isNotEmpty() && charCount + nextCost > MAX_BATCH_CHARS) break
                batchIndices.add(idx)
                charCount += nextCost
                cursor++
            }

            val joined = batchIndices.joinToString("\n") {
                lines[it].originalText.trim().replace("\n", " ")
            }
            val batchResult = translateLineToIndonesian(joined)
            val split = batchResult?.split('\n')?.map { it.trim() }

            if (split != null && split.size == batchIndices.size) {
                for (j in batchIndices.indices) {
                    val idx = batchIndices[j]
                    val source = lines[idx].originalText.trim()
                    val candidate = split[j]
                    if (candidate.isNotEmpty() && !candidate.equals(source, ignoreCase = true)) {
                        translatedByIndex[idx] = candidate
                    }
                }
            } else if (batchIndices.size == 1) {
                val idx = batchIndices[0]
                if (!batchResult.isNullOrBlank()) {
                    translatedByIndex[idx] = batchResult
                }
            } else {
                // Fallback to per-line only if network responded with mismatched line breaks
                if (batchResult != null) {
                    for (idx in batchIndices) {
                        val single = translateLineToIndonesian(lines[idx].originalText)
                        if (!single.isNullOrBlank()) {
                            translatedByIndex[idx] = single
                        }
                    }
                }
            }
        }

        return lines.mapIndexed { index, input ->
            val translated = translatedByIndex[index]
            if (translated != null) input.copy(translationId = translated) else input
        }
    }

    internal fun parseTranslateResponse(rawJson: String): String? {
        val root = JSONArray(rawJson)
        val sentences = root.optJSONArray(0) ?: return null
        val sb = StringBuilder()
        for (i in 0 until sentences.length()) {
            val segment = sentences.optJSONArray(i) ?: continue
            val chunk = segment.optString(0, "")
            if (chunk.isNotEmpty()) sb.append(chunk)
        }
        return sb.toString().takeIf { it.isNotBlank() }
    }

    companion object {
        private const val MAX_BATCH_CHARS = 1400
    }
}
