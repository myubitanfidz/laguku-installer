package com.laguku.installer.installer

import com.laguku.installer.lyrics.HttpTextResponse
import com.laguku.installer.lyrics.YoutubeSubtitleFetcher
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import kotlin.math.abs

data class InnerTubeSearchCandidate(
    val videoId: String,
    val title: String,
    val artist: String,
    val durationMs: Long?
)

/**
 * Pure-Kotlin native YouTube InnerTube extractor running directly on Android without
 * external Python/Node servers:
 * 1. Searches via `https://music.youtube.com/youtubei/v1/search` and matches duration (<= 4000 ms).
 * 2. Extracts direct highest-bitrate audio streams + `fmt=vtt` captions via
 *    `https://www.youtube.com/youtubei/v1/player` (`ANDROID_MUSIC` and `IOS` contexts).
 */
class InnerTubeAudioExtractor(
    private val httpPost: (String, Map<String, String>, String) -> HttpTextResponse = ::defaultJsonPost
) {

    fun resolveAudioStream(
        queryOrUrl: String,
        isrc: String? = null,
        targetDurationMs: Long? = null
    ): ResolvedAudioStream? {
        val explicitVideoId = FullAudioResolver.extractVideoId(queryOrUrl)
        if (explicitVideoId != null) {
            return extractPlayerStream(explicitVideoId)
        }
        val candidate = searchBestVideo(queryOrUrl, isrc, targetDurationMs) ?: return null
        val stream = extractPlayerStream(candidate.videoId) ?: return null
        return if (stream.title.isBlank() && candidate.title.isNotBlank()) {
            stream.copy(title = candidate.title, artist = candidate.artist.ifBlank { stream.artist })
        } else {
            stream
        }
    }

    fun searchBestVideo(
        query: String,
        isrc: String? = null,
        targetDurationMs: Long? = null
    ): InnerTubeSearchCandidate? {
        val queriesToTry = buildList {
            if (!isrc.isNullOrBlank()) add(isrc.trim())
            if (query.isNotBlank()) add(query.trim())
        }

        for (q in queriesToTry) {
            val candidates = fetchSearchCandidates(q)
            if (candidates.isNotEmpty()) {
                return pickBestCandidate(candidates, targetDurationMs)
            }
        }
        return null
    }

    internal fun fetchSearchCandidates(query: String): List<InnerTubeSearchCandidate> {
        return runCatching {
            val payload = JSONObject().apply {
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", "WEB_REMIX")
                        put("clientVersion", "1.20241120.01.00")
                        put("hl", "en")
                        put("gl", "US")
                    })
                })
                put("query", query)
                put("params", "EgWKAQIIAWoMEAMQBBAJEAoQBRAV") // Songs filter
            }.toString()

            val resp = httpPost(
                YT_MUSIC_SEARCH_URL,
                mapOf(
                    "Content-Type" to "application/json",
                    "User-Agent" to ANDROID_USER_AGENT,
                    "Origin" to "https://music.youtube.com"
                ),
                payload
            )
            if (resp.statusCode !in 200..299 || resp.body.isBlank()) return@runCatching emptyList()
            parseSearchCandidates(JSONObject(resp.body))
        }.getOrDefault(emptyList())
    }

    internal fun parseSearchCandidates(root: JSONObject): List<InnerTubeSearchCandidate> {
        val results = ArrayList<InnerTubeSearchCandidate>()
        val seenIds = HashSet<String>()
        collectSearchRenderers(root, results, seenIds)
        return results
    }

    private fun collectSearchRenderers(
        node: Any?,
        out: MutableList<InnerTubeSearchCandidate>,
        seenIds: MutableSet<String>
    ) {
        when (node) {
            is JSONObject -> {
                val musicItem = node.optJSONObject("musicResponsiveListItemRenderer")
                if (musicItem != null) {
                    parseMusicListItem(musicItem)?.let { cand ->
                        if (seenIds.add(cand.videoId)) out.add(cand)
                    }
                }
                val videoItem = node.optJSONObject("videoRenderer")
                if (videoItem != null) {
                    parseStandardVideoItem(videoItem)?.let { cand ->
                        if (seenIds.add(cand.videoId)) out.add(cand)
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (key == "musicResponsiveListItemRenderer" || key == "videoRenderer") continue
                    collectSearchRenderers(node.opt(key), out, seenIds)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectSearchRenderers(node.opt(i), out, seenIds)
                }
            }
        }
    }

    private fun parseMusicListItem(item: JSONObject): InnerTubeSearchCandidate? {
        val videoId = item.optJSONObject("playlistItemData")?.optString("videoId", "")
            ?.takeIf { it.isNotBlank() }
            ?: item.optJSONObject("overlay")
                ?.optJSONObject("musicItemThumbnailOverlayRenderer")
                ?.optJSONObject("content")
                ?.optJSONObject("musicPlayButtonRenderer")
                ?.optJSONObject("playNavigationEndpoint")
                ?.optJSONObject("watchEndpoint")
                ?.optString("videoId", "")
                ?.takeIf { it.isNotBlank() }
            ?: return null

        val flexCols = item.optJSONArray("flexColumns") ?: JSONArray()
        val title = extractFlexRunsText(flexCols.optJSONObject(0)).orEmpty()
        val subtitleRuns = flexCols.optJSONObject(1)
            ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
            ?.optJSONObject("text")
            ?.optJSONArray("runs")

        var artist = ""
        var durationMs: Long? = null
        if (subtitleRuns != null) {
            for (i in 0 until subtitleRuns.length()) {
                val text = subtitleRuns.optJSONObject(i)?.optString("text", "")?.trim().orEmpty()
                if (text.isEmpty() || text == "•") continue
                val parsedDur = parseDurationTextMs(text)
                if (parsedDur != null) {
                    durationMs = parsedDur
                } else if (artist.isEmpty() && !text.equals("Song", ignoreCase = true) &&
                    !text.equals("Video", ignoreCase = true)
                ) {
                    artist = text
                }
            }
        }
        return InnerTubeSearchCandidate(videoId, title, artist, durationMs)
    }

    private fun parseStandardVideoItem(item: JSONObject): InnerTubeSearchCandidate? {
        val videoId = item.optString("videoId", "").trim()
        if (videoId.isEmpty()) return null
        val title = item.optJSONObject("title")?.optJSONArray("runs")
            ?.optJSONObject(0)?.optString("text", "").orEmpty()
        val artist = item.optJSONObject("ownerText")?.optJSONArray("runs")
            ?.optJSONObject(0)?.optString("text", "").orEmpty()
        val durText = item.optJSONObject("lengthText")?.optString("simpleText", "").orEmpty()
        return InnerTubeSearchCandidate(videoId, title, artist, parseDurationTextMs(durText))
    }

    private fun extractFlexRunsText(colObj: JSONObject?): String? {
        val runs = colObj?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
            ?.optJSONObject("text")
            ?.optJSONArray("runs") ?: return null
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text", "").orEmpty())
        }
        return sb.toString().trim().takeIf { it.isNotEmpty() }
    }

    internal fun pickBestCandidate(
        candidates: List<InnerTubeSearchCandidate>,
        targetDurationMs: Long?
    ): InnerTubeSearchCandidate? {
        if (candidates.isEmpty()) return null
        if (targetDurationMs == null || targetDurationMs <= 0L) return candidates.first()

        val withDuration = candidates.filter { it.durationMs != null && it.durationMs > 0L }
        if (withDuration.isEmpty()) return candidates.first()

        val withinTolerance = withDuration
            .filter { abs(it.durationMs!! - targetDurationMs) <= DURATION_TOLERANCE_MS }
            .minByOrNull { abs(it.durationMs!! - targetDurationMs) }
        if (withinTolerance != null) return withinTolerance

        return withDuration.minByOrNull { abs(it.durationMs!! - targetDurationMs) } ?: candidates.first()
    }

    fun extractPlayerStream(videoId: String): ResolvedAudioStream? {
        val contexts = listOf(
            PlayerClientContext(
                clientName = "ANDROID_MUSIC",
                clientVersion = "7.29.52",
                userAgent = ANDROID_USER_AGENT,
                extraFields = mapOf(
                    "androidSdkVersion" to 34,
                    "osName" to "Android",
                    "osVersion" to "14"
                )
            ),
            PlayerClientContext(
                clientName = "IOS",
                clientVersion = "19.45.4",
                userAgent = IOS_USER_AGENT,
                extraFields = mapOf(
                    "deviceMake" to "Apple",
                    "deviceModel" to "iPhone16,2",
                    "osName" to "iPhone",
                    "osVersion" to "18.1.0.22B83"
                )
            )
        )

        for (ctx in contexts) {
            val stream = requestPlayerWithContext(videoId, ctx)
            if (stream != null) return stream
        }
        return null
    }

    private fun requestPlayerWithContext(
        videoId: String,
        ctx: PlayerClientContext
    ): ResolvedAudioStream? {
        return runCatching {
            val clientJson = JSONObject().apply {
                put("clientName", ctx.clientName)
                put("clientVersion", ctx.clientVersion)
                put("hl", "en")
                put("gl", "US")
                for ((k, v) in ctx.extraFields) put(k, v)
            }
            val payload = JSONObject().apply {
                put("context", JSONObject().apply { put("client", clientJson) })
                put("videoId", videoId)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
            }.toString()

            val resp = httpPost(
                YT_PLAYER_URL,
                mapOf(
                    "Content-Type" to "application/json",
                    "User-Agent" to ctx.userAgent
                ),
                payload
            )
            if (resp.statusCode !in 200..299 || resp.body.isBlank()) return@runCatching null
            parsePlayerResponse(JSONObject(resp.body), ctx.clientName)
        }.getOrNull()
    }

    internal fun parsePlayerResponse(
        root: JSONObject,
        clientTag: String
    ): ResolvedAudioStream? {
        val adaptiveFormats = root.optJSONObject("streamingData")?.optJSONArray("adaptiveFormats")
            ?: return null
        val videoDetails = root.optJSONObject("videoDetails")
        val title = videoDetails?.optString("title", "").orEmpty()
        val author = videoDetails?.optString("author", "").orEmpty()
        val durationSec = videoDetails?.optString("lengthSeconds", "0")?.toLongOrNull() ?: 0L

        val captionTracks = root.optJSONObject("captions")
            ?.optJSONObject("playerCaptionsTracklistRenderer")
            ?.optJSONArray("captionTracks")
        val subtitleUrl = YoutubeSubtitleFetcher.pickBestCaptionUrl(captionTracks)

        var best: ResolvedAudioStream? = null
        for (i in 0 until adaptiveFormats.length()) {
            val fmt = adaptiveFormats.optJSONObject(i) ?: continue
            val mimeType = fmt.optString("mimeType", "")
            if (!mimeType.startsWith("audio/", ignoreCase = true)) continue
            val directUrl = fmt.optString("url", "").trim()
            if (directUrl.isEmpty()) continue
            val bitrate = fmt.optInt("bitrate", 0)

            if (best == null || bitrate > best.bitrateBps) {
                best = ResolvedAudioStream(
                    url = directUrl,
                    mimeType = mimeType.substringBefore(';').trim(),
                    bitrateBps = bitrate,
                    durationSeconds = durationSec,
                    title = title,
                    artist = author,
                    sourceInstance = "innertube:$clientTag",
                    subtitleUrl = subtitleUrl
                )
            }
        }
        return best
    }

    private data class PlayerClientContext(
        val clientName: String,
        val clientVersion: String,
        val userAgent: String,
        val extraFields: Map<String, Any>
    )

    companion object {
        const val DURATION_TOLERANCE_MS = 4_000L
        const val YT_MUSIC_SEARCH_URL = "https://music.youtube.com/youtubei/v1/search?prettyPrint=false"
        const val YT_PLAYER_URL = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"

        private const val ANDROID_USER_AGENT =
            "com.google.android.apps.youtube.music/7.29.52 (Linux; U; Android 14) gzip"
        private const val IOS_USER_AGENT =
            "com.google.ios.youtube/19.45.4 (iPhone16,2; U; CPU iOS 18_1_0 like Mac OS X)"

        fun parseDurationTextMs(text: String): Long? {
            val clean = text.trim()
            if (!clean.contains(':')) return null
            val parts = clean.split(':')
            if (parts.size !in 2..3) return null
            val numbers = parts.map { it.toLongOrNull() ?: return null }
            return when (numbers.size) {
                2 -> ((numbers[0] * 60L) + numbers[1]) * 1000L
                3 -> ((numbers[0] * 3600L) + (numbers[1] * 60L) + numbers[2]) * 1000L
                else -> null
            }
        }

        fun defaultJsonPost(
            urlString: String,
            headers: Map<String, String>,
            body: String
        ): HttpTextResponse {
            val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5_000
                readTimeout = 7_000
                for ((k, v) in headers) setRequestProperty(k, v)
            }
            return try {
                conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val respBody = stream?.let {
                    BufferedReader(InputStreamReader(it, StandardCharsets.UTF_8)).use { r -> r.readText() }
                }.orEmpty()
                HttpTextResponse(status, respBody)
            } finally {
                conn.disconnect()
            }
        }
    }
}
