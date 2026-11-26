package com.laguku.installer.lyrics

import com.laguku.installer.installer.FullAudioResolver
import org.json.JSONArray
import org.json.JSONObject

/**
 * Fetches YouTube closed-captions/subtitles (WebVTT from Piped/custom backends or
 * Invidious `/api/v1/captions/{videoId}`) and converts cues into synced [LyricLineInput]
 * lines as a fallback when LRCLIB has no lyrics.
 */
class YoutubeSubtitleFetcher(
    private val httpGet: (String) -> HttpTextResponse = FullAudioResolver::defaultShortTimeoutGet
) {

    fun fetchSubtitlesAsLines(subtitleUrl: String): List<LyricLineInput> {
        val trimmed = subtitleUrl.trim()
        if (trimmed.isEmpty()) return emptyList()

        return runCatching {
            val resp = httpGet(trimmed)
            if (resp.statusCode !in 200..299 || resp.body.isBlank()) return@runCatching emptyList()
            parseWebVtt(resp.body)
        }.getOrDefault(emptyList())
    }

    fun fetchFromInvidious(baseUrl: String, videoId: String): List<LyricLineInput> {
        val cleanBase = baseUrl.trimEnd('/')
        val cleanId = videoId.trim()
        if (cleanBase.isEmpty() || cleanId.isEmpty()) return emptyList()

        return runCatching {
            val listResp = httpGet("$cleanBase/api/v1/captions/$cleanId")
            if (listResp.statusCode !in 200..299 || listResp.body.isBlank()) return@runCatching emptyList()

            val captions = JSONObject(listResp.body).optJSONArray("captions") ?: JSONArray()
            var selectedUrl: String? = null
            for (i in 0 until captions.length()) {
                val item = captions.optJSONObject(i) ?: continue
                val url = item.optString("url", "").trim()
                if (url.isEmpty()) continue
                val lang = item.optString("languageCode", item.optString("language_code", "")).lowercase()
                if (lang == "id" || lang == "en" || selectedUrl == null) {
                    selectedUrl = if (url.startsWith("http")) url else "$cleanBase$url"
                    if (lang == "id") break
                }
            }
            if (selectedUrl != null) fetchSubtitlesAsLines(selectedUrl) else emptyList()
        }.getOrDefault(emptyList())
    }

    companion object {
        private val VTT_TIMING_REGEX = Regex(
            """^\s*(?:(\d{1,2}):)?(\d{2}):(\d{2})\.(\d{3})\s*-->\s*(?:(\d{1,2}):)?(\d{2}):(\d{2})\.(\d{3}).*$"""
        )
        private val INLINE_TAG_REGEX = Regex("""<[^>]+>""")

        fun ensureVttFormat(url: String): String {
            val trimmed = url.trim()
            if (trimmed.isEmpty()) return trimmed
            if (trimmed.contains("fmt=vtt", ignoreCase = true)) return trimmed
            val sep = if (trimmed.contains('?')) '&' else '?'
            return "$trimmed${sep}fmt=vtt"
        }

        fun pickBestCaptionUrl(
            captionTracks: JSONArray?,
            preferredLang: String? = null
        ): String? {
            if (captionTracks == null || captionTracks.length() == 0) return null
            var preferredMatch: String? = null
            var indonesianMatch: String? = null
            var englishMatch: String? = null
            var manualFallback: String? = null
            var anyFallback: String? = null

            for (i in 0 until captionTracks.length()) {
                val track = captionTracks.optJSONObject(i) ?: continue
                val baseUrl = track.optString("baseUrl", track.optString("url", "")).trim()
                if (baseUrl.isEmpty()) continue
                val lang = track.optString(
                    "languageCode",
                    track.optString("code", track.optString("language_code", ""))
                ).lowercase()
                val kind = track.optString("kind", "").lowercase()
                val vttUrl = ensureVttFormat(baseUrl)

                if (!preferredLang.isNullOrBlank() && lang.startsWith(preferredLang.lowercase())) {
                    if (preferredMatch == null || kind != "asr") preferredMatch = vttUrl
                }
                if (lang.startsWith("id") && (indonesianMatch == null || kind != "asr")) {
                    indonesianMatch = vttUrl
                }
                if (lang.startsWith("en") && (englishMatch == null || kind != "asr")) {
                    englishMatch = vttUrl
                }
                if (kind != "asr" && manualFallback == null) manualFallback = vttUrl
                if (anyFallback == null) anyFallback = vttUrl
            }
            return preferredMatch ?: indonesianMatch ?: englishMatch ?: manualFallback ?: anyFallback
        }

        fun parseWebVtt(vttText: String): List<LyricLineInput> {
            val rawLines = vttText.replace("\r\n", "\n").replace('\r', '\n').lines()
            val parsed = ArrayList<LyricLineInput>()
            var i = 0

            while (i < rawLines.size) {
                val line = rawLines[i].trim()
                val match = VTT_TIMING_REGEX.matchEntire(line)
                if (match == null) {
                    i++
                    continue
                }

                val startMs = parseVttMillis(
                    hoursStr = match.groupValues[1],
                    minutesStr = match.groupValues[2],
                    secondsStr = match.groupValues[3],
                    millisStr = match.groupValues[4]
                )

                val cueTextLines = ArrayList<String>()
                i++
                while (i < rawLines.size) {
                    val cueLine = rawLines[i].trim()
                    if (cueLine.isEmpty()) break
                    if (VTT_TIMING_REGEX.matches(cueLine)) break
                    val stripped = cleanCueText(cueLine)
                    if (stripped.isNotEmpty()) cueTextLines.add(stripped)
                    i++
                }

                val combined = cueTextLines.joinToString(" ").replace(Regex("""\s+"""), " ").trim()
                if (combined.isNotEmpty()) {
                    // Deduplicate rolling YouTube auto-captions that repeat the previous cue verbatim
                    val previous = parsed.lastOrNull()
                    if (previous == null || !previous.originalText.equals(combined, ignoreCase = true)) {
                        parsed.add(LyricLineInput(timestampMs = startMs, originalText = combined))
                    }
                }
            }
            return parsed.sortedBy { it.timestampMs }
        }

        private fun parseVttMillis(
            hoursStr: String,
            minutesStr: String,
            secondsStr: String,
            millisStr: String
        ): Long {
            val hours = hoursStr.toLongOrNull() ?: 0L
            val minutes = minutesStr.toLongOrNull() ?: 0L
            val seconds = secondsStr.toLongOrNull() ?: 0L
            val millis = millisStr.toLongOrNull() ?: 0L
            return (hours * 3_600_000L) + (minutes * 60_000L) + (seconds * 1_000L) + millis
        }

        private fun cleanCueText(raw: String): String {
            return raw.replace(INLINE_TAG_REGEX, "")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&nbsp;", " ")
                .trim()
        }
    }
}
