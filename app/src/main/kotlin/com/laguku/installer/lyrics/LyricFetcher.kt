package com.laguku.installer.lyrics

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

data class LrclibTrackResult(
    val id: Long,
    val trackName: String,
    val artistName: String,
    val albumName: String,
    val durationSeconds: Double?,
    val plainLyrics: String?,
    val syncedLyrics: String?
)

data class HttpTextResponse(
    val statusCode: Int,
    val body: String
)

/**
 * Lightweight HTTP client for LRCLIB (`/api/get`, `/api/search`) and raw `.lrc` parser.
 */
class LyricFetcher(
    private val baseUrl: String = "https://lrclib.net",
    private val httpGet: (String) -> HttpTextResponse = ::defaultHttpGet
) {

    fun fetchByMetadata(
        trackName: String,
        artistName: String,
        albumName: String? = null,
        durationSeconds: Int? = null
    ): LrclibTrackResult? {
        val params = ArrayList<String>(4)
        params.add("track_name=${encode(trackName)}")
        params.add("artist_name=${encode(artistName)}")
        if (!albumName.isNullOrBlank()) params.add("album_name=${encode(albumName)}")
        if (durationSeconds != null && durationSeconds > 0) params.add("duration=$durationSeconds")

        val url = "${baseUrl.trimEnd('/')}/api/get?${params.joinToString("&")}"
        val response = httpGet(url)
        if (response.statusCode !in 200..299 || response.body.isBlank()) return null
        return parseTrackJson(JSONObject(response.body))
    }

    fun search(query: String): List<LrclibTrackResult> {
        if (query.isBlank()) return emptyList()
        val url = "${baseUrl.trimEnd('/')}/api/search?q=${encode(query)}"
        val response = httpGet(url)
        if (response.statusCode !in 200..299 || response.body.isBlank()) return emptyList()

        val array = JSONArray(response.body)
        val results = ArrayList<LrclibTrackResult>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            results.add(parseTrackJson(obj))
        }
        return results
    }

    private fun parseTrackJson(json: JSONObject): LrclibTrackResult {
        val duration = if (json.isNull("duration")) null else json.optDouble("duration")
        return LrclibTrackResult(
            id = json.optLong("id", 0L),
            trackName = json.optString("trackName", ""),
            artistName = json.optString("artistName", ""),
            albumName = json.optString("albumName", ""),
            durationSeconds = duration?.takeIf { !it.isNaN() },
            plainLyrics = json.optString("plainLyrics", "").takeIf { !json.isNull("plainLyrics") && it.isNotBlank() },
            syncedLyrics = json.optString("syncedLyrics", "").takeIf { !json.isNull("syncedLyrics") && it.isNotBlank() }
        )
    }

    private fun encode(value: String): String {
        return URLEncoder.encode(value.trim(), StandardCharsets.UTF_8.name())
    }

    companion object {
        private val LINE_TAG_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:\.(\d{1,3}))?]""")
        private val WORD_TAG_REGEX = Regex("""<(\d{1,3}):(\d{2})(?:\.(\d{1,3}))?>\s*([^<]+)""")
        private val META_TAG_REGEX = Regex("""^\[[a-zA-Z]+:.*]$""")

        fun parseWebVtt(vttText: String): List<LyricLineInput> =
            YoutubeSubtitleFetcher.parseWebVtt(vttText)

        fun parseRawLrc(rawLrc: String): List<LyricLineInput> {
            val parsed = ArrayList<LyricLineInput>()
            for (rawLine in rawLrc.lines()) {
                val line = rawLine.trim()
                if (line.isEmpty() || META_TAG_REGEX.matches(line)) continue

                val lineMatches = LINE_TAG_REGEX.findAll(line).toList()
                if (lineMatches.isEmpty()) continue

                val bodyStart = lineMatches.last().range.last + 1
                val body = if (bodyStart < line.length) line.substring(bodyStart).trim() else ""
                if (body.isEmpty()) continue

                val wordTokens = parseWordTokens(body)
                val cleanOriginal = if (wordTokens.isNotEmpty()) {
                    wordTokens.joinToString(" ") { it.text }
                } else {
                    body
                }

                for (match in lineMatches) {
                    val tsMs = parseTimestampMs(
                        minutesStr = match.groupValues[1],
                        secondsStr = match.groupValues[2],
                        fractionStr = match.groupValues[3]
                    )
                    parsed.add(
                        LyricLineInput(
                            timestampMs = tsMs,
                            originalText = cleanOriginal,
                            wordTokens = wordTokens
                        )
                    )
                }
            }
            return parsed.sortedBy { it.timestampMs }
        }

        private fun parseWordTokens(body: String): List<WordToken> {
            val matches = WORD_TAG_REGEX.findAll(body).toList()
            if (matches.isEmpty()) return emptyList()
            return matches.mapNotNull { m ->
                val text = m.groupValues[4].trim()
                if (text.isEmpty()) return@mapNotNull null
                val ts = parseTimestampMs(m.groupValues[1], m.groupValues[2], m.groupValues[3])
                WordToken(ts, text)
            }
        }

        private fun parseTimestampMs(
            minutesStr: String,
            secondsStr: String,
            fractionStr: String
        ): Long {
            val minutes = minutesStr.toLongOrNull() ?: 0L
            val seconds = secondsStr.toLongOrNull() ?: 0L
            val millis = when (fractionStr.length) {
                0 -> 0L
                1 -> (fractionStr.toLongOrNull() ?: 0L) * 100L
                2 -> (fractionStr.toLongOrNull() ?: 0L) * 10L
                else -> fractionStr.substring(0, 3).toLongOrNull() ?: 0L
            }
            return (minutes * 60_000L) + (seconds * 1_000L) + millis
        }

        fun defaultHttpGet(urlString: String): HttpTextResponse {
            val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("User-Agent", "LagukuMusicInstaller/1.0 (Android)")
                setRequestProperty("Accept", "application/json")
            }
            return try {
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val body = if (stream != null) {
                    BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { it.readText() }
                } else {
                    ""
                }
                HttpTextResponse(status, body)
            } finally {
                conn.disconnect()
            }
        }
    }
}
