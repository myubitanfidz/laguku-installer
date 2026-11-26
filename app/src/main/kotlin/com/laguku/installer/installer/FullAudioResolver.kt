package com.laguku.installer.installer

import com.laguku.installer.lyrics.HttpTextResponse
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

data class ResolvedAudioStream(
    val url: String,
    val mimeType: String,
    val bitrateBps: Int,
    val durationSeconds: Long,
    val title: String,
    val artist: String,
    val sourceInstance: String,
    val subtitleUrl: String? = null
)

/**
 * Resolves full-length audio streams for song queries or music page URLs by rotating
 * across healthy public Piped and Invidious instances with short timeouts, returning
 * `null` cleanly so callers can fall back to iTunes previews when offline.
 */
class FullAudioResolver(
    private val pipedInstances: List<String> = DEFAULT_PIPED_INSTANCES,
    private val invidiousInstances: List<String> = DEFAULT_INVIDIOUS_INSTANCES,
    private val customBackendUrl: String? = null,
    private val innerTubeExtractor: InnerTubeAudioExtractor? = InnerTubeAudioExtractor(),
    private val httpGet: (String) -> HttpTextResponse = ::defaultShortTimeoutGet
) {

    fun resolveFullAudioStream(
        queryOrUrl: String,
        artistHint: String = "",
        titleHint: String = "",
        targetDurationMs: Long? = null,
        isrc: String? = null
    ): ResolvedAudioStream? {
        val trimmed = queryOrUrl.trim()
        if (trimmed.isEmpty()) return null

        val explicitVideoId = extractVideoId(trimmed)
        val searchQuery = buildSearchQuery(trimmed, artistHint, titleHint)

        if (innerTubeExtractor != null) {
            val innerTubeQuery = if (explicitVideoId != null) trimmed else searchQuery
            innerTubeExtractor.resolveAudioStream(
                queryOrUrl = innerTubeQuery,
                isrc = isrc,
                targetDurationMs = targetDurationMs
            )?.let { return it }
        }

        val customBase = customBackendUrl?.trim()?.trimEnd('/')?.takeIf {
            it.startsWith("http://") || it.startsWith("https://")
        }
        if (customBase != null) {
            resolveViaCustomYtDlpBackend(customBase, trimmed, searchQuery)?.let { return it }
            resolveViaPiped(customBase, explicitVideoId, searchQuery)?.let { return it }
            resolveViaInvidious(customBase, explicitVideoId, searchQuery)?.let { return it }
        }

        for (instance in pipedInstances) {
            val base = instance.trimEnd('/')
            if (base == customBase) continue
            val resolved = resolveViaPiped(base, explicitVideoId, searchQuery)
            if (resolved != null) return resolved
        }

        for (instance in invidiousInstances) {
            val base = instance.trimEnd('/')
            if (base == customBase) continue
            val resolved = resolveViaInvidious(base, explicitVideoId, searchQuery)
            if (resolved != null) return resolved
        }

        return null
    }

    private fun resolveViaCustomYtDlpBackend(
        baseUrl: String,
        rawInput: String,
        searchQuery: String
    ): ResolvedAudioStream? {
        val targetQuery = if (rawInput.startsWith("http://") || rawInput.startsWith("https://")) {
            rawInput
        } else {
            searchQuery
        }
        if (targetQuery.isBlank()) return null

        val encoded = URLEncoder.encode(targetQuery, StandardCharsets.UTF_8.name())
        val endpoints = listOf("$baseUrl/resolve?q=$encoded", "$baseUrl?q=$encoded")

        for (endpoint in endpoints) {
            val resolved = runCatching {
                val resp = httpGet(endpoint)
                if (resp.statusCode !in 200..299 || resp.body.isBlank()) return@runCatching null
                val json = JSONObject(resp.body)
                val audioUrl = json.optString("audioUrl", "").trim()
                if (audioUrl.isEmpty()) return@runCatching null
                val subtitleUrl = json.optString("subtitleUrl", "").trim().takeIf { it.isNotEmpty() }
                ResolvedAudioStream(
                    url = audioUrl,
                    mimeType = json.optString("mimeType", "audio/mp4").ifBlank { "audio/mp4" },
                    bitrateBps = json.optInt("bitrate", 256_000),
                    durationSeconds = json.optLong("duration", 0L),
                    title = json.optString("title", ""),
                    artist = json.optString("artist", ""),
                    sourceInstance = baseUrl,
                    subtitleUrl = subtitleUrl
                )
            }.getOrNull()
            if (resolved != null) return resolved
        }
        return null
    }

    private fun resolveViaPiped(
        baseUrl: String,
        explicitVideoId: String?,
        searchQuery: String
    ): ResolvedAudioStream? {
        return runCatching {
            val videoId = explicitVideoId ?: searchPipedVideoId(baseUrl, searchQuery) ?: return null
            val streamResp = httpGet("$baseUrl/streams/$videoId")
            if (streamResp.statusCode !in 200..299 || streamResp.body.isBlank()) return null

            val root = JSONObject(streamResp.body)
            val audioStreams = root.optJSONArray("audioStreams") ?: return null
            val title = root.optString("title", "")
            val uploader = root.optString("uploader", "")
            val duration = root.optLong("duration", 0L)
            val subtitleUrl = pickPreferredSubtitleUrl(baseUrl, root.optJSONArray("subtitles"))

            var bestStream: ResolvedAudioStream? = null
            for (i in 0 until audioStreams.length()) {
                val item = audioStreams.optJSONObject(i) ?: continue
                if (item.optBoolean("videoOnly", false)) continue
                val streamUrl = item.optString("url", "").trim()
                if (streamUrl.isEmpty()) continue
                val bitrate = item.optInt("bitrate", 0)
                val mimeType = item.optString("mimeType", "audio/mp4")

                if (bestStream == null || bitrate > bestStream.bitrateBps) {
                    bestStream = ResolvedAudioStream(
                        url = streamUrl,
                        mimeType = mimeType,
                        bitrateBps = bitrate,
                        durationSeconds = duration,
                        title = title,
                        artist = uploader,
                        sourceInstance = baseUrl,
                        subtitleUrl = subtitleUrl
                    )
                }
            }
            bestStream
        }.getOrNull()
    }

    private fun searchPipedVideoId(baseUrl: String, query: String): String? {
        if (query.isBlank()) return null
        val encoded = URLEncoder.encode(query, StandardCharsets.UTF_8.name())
        val searchResp = httpGet("$baseUrl/search?q=$encoded&filter=music_songs")
        if (searchResp.statusCode !in 200..299 || searchResp.body.isBlank()) return null

        val root = JSONObject(searchResp.body)
        val items = root.optJSONArray("items") ?: return null
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val urlField = item.optString("url", "")
            val extracted = extractVideoId(urlField)
                ?: urlField.substringAfter("v=", "").substringBefore('&').takeIf { it.isNotBlank() }
            if (!extracted.isNullOrBlank()) return extracted
        }
        return null
    }

    private fun resolveViaInvidious(
        baseUrl: String,
        explicitVideoId: String?,
        searchQuery: String
    ): ResolvedAudioStream? {
        return runCatching {
            val videoId = explicitVideoId ?: searchInvidiousVideoId(baseUrl, searchQuery) ?: return null
            val videoResp = httpGet("$baseUrl/api/v1/videos/$videoId")
            if (videoResp.statusCode !in 200..299 || videoResp.body.isBlank()) return null

            val root = JSONObject(videoResp.body)
            val adaptiveFormats = root.optJSONArray("adaptiveFormats") ?: return null
            val title = root.optString("title", "")
            val author = root.optString("author", "")
            val duration = root.optLong("lengthSeconds", 0L)
            val subtitleUrl = pickPreferredSubtitleUrl(baseUrl, root.optJSONArray("captions"))

            var bestStream: ResolvedAudioStream? = null
            for (i in 0 until adaptiveFormats.length()) {
                val item = adaptiveFormats.optJSONObject(i) ?: continue
                val type = item.optString("type", "")
                if (!type.startsWith("audio/", ignoreCase = true)) continue
                val streamUrl = item.optString("url", "").trim()
                if (streamUrl.isEmpty()) continue
                val bitrate = item.optString("bitrate", "0").toIntOrNull()
                    ?: item.optInt("bitrate", 0)

                if (bestStream == null || bitrate > bestStream.bitrateBps) {
                    bestStream = ResolvedAudioStream(
                        url = streamUrl,
                        mimeType = type.substringBefore(';').trim(),
                        bitrateBps = bitrate,
                        durationSeconds = duration,
                        title = title,
                        artist = author,
                        sourceInstance = baseUrl,
                        subtitleUrl = subtitleUrl
                    )
                }
            }
            bestStream
        }.getOrNull()
    }

    private fun pickPreferredSubtitleUrl(baseUrl: String, array: JSONArray?): String? {
        if (array == null || array.length() == 0) return null
        var fallbackUrl: String? = null
        var englishUrl: String? = null
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val rawUrl = item.optString("url", "").trim()
            if (rawUrl.isEmpty()) continue
            val resolvedUrl = if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) {
                rawUrl
            } else {
                "$baseUrl${if (rawUrl.startsWith("/")) "" else "/"}$rawUrl"
            }
            val lang = item.optString("code", item.optString("languageCode", "")).lowercase()
            if (lang == "id") return resolvedUrl
            if (lang.startsWith("en") && englishUrl == null) englishUrl = resolvedUrl
            if (fallbackUrl == null) fallbackUrl = resolvedUrl
        }
        return englishUrl ?: fallbackUrl
    }

    private fun searchInvidiousVideoId(baseUrl: String, query: String): String? {
        if (query.isBlank()) return null
        val encoded = URLEncoder.encode(query, StandardCharsets.UTF_8.name())
        val searchResp = httpGet("$baseUrl/api/v1/search?q=$encoded&type=video")
        if (searchResp.statusCode !in 200..299 || searchResp.body.isBlank()) return null

        val array = JSONArray(searchResp.body)
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val vid = item.optString("videoId", "").trim()
            if (vid.isNotEmpty()) return vid
        }
        return null
    }

    private fun buildSearchQuery(queryOrUrl: String, artistHint: String, titleHint: String): String {
        val hint = listOf(artistHint.trim(), titleHint.trim())
            .filter { it.isNotEmpty() && !it.equals("Laguku Artist", ignoreCase = true) }
            .joinToString(" ")
        return hint.ifBlank { queryOrUrl }
    }

    companion object {
        const val PREFS_NAME = "laguku_installer_prefs"
        const val KEY_CUSTOM_BACKEND_URL = "custom_backend_url"

        val DEFAULT_PIPED_INSTANCES = listOf(
            "https://pipedapi.kavin.rocks",
            "https://pipedapi.tokhmi.xyz",
            "https://pipedapi.adminforge.de"
        )

        val DEFAULT_INVIDIOUS_INSTANCES = listOf(
            "https://inv.nadeko.net",
            "https://invidious.nerdvpn.de",
            "https://yewtu.be"
        )

        private val VIDEO_ID_REGEX = Regex("""^[A-Za-z0-9_-]{11}$""")
        private val EMBEDDED_URL_REGEX = Regex("""https?://\S+""")

        /**
         * Extracts a direct URL or song title query from Android `ACTION_SEND` `EXTRA_TEXT` payloads.
         */
        fun extractSharedQuery(sharedText: String?): String? {
            val trimmed = sharedText?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            val urlMatch = EMBEDDED_URL_REGEX.find(trimmed)?.value
            if (!urlMatch.isNullOrBlank()) {
                return urlMatch.trimEnd('.', ',', ')', ']', '"', '\'')
            }
            return trimmed
        }

        fun extractVideoId(input: String): String? {
            val trimmed = input.trim()
            if (trimmed.isEmpty()) return null
            if (VIDEO_ID_REGEX.matches(trimmed)) return trimmed

            val lower = trimmed.lowercase()
            if (lower.startsWith("/watch")) {
                val id = trimmed.substringAfter("v=", "").substringBefore('&').substringBefore('#')
                return id.takeIf { VIDEO_ID_REGEX.matches(it) }
            }

            if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null

            return runCatching {
                val parsed = URL(trimmed)
                val host = parsed.host.lowercase()
                val path = parsed.path.orEmpty()
                val query = parsed.query.orEmpty()

                if (host == "youtu.be" || host.endsWith(".youtu.be")) {
                    val seg = path.trim('/').substringBefore('/')
                    return@runCatching seg.takeIf { VIDEO_ID_REGEX.matches(it) }
                }

                val isVideoPageHost = host.contains("youtube.com") ||
                    host.contains("piped") ||
                    host.contains("invidious") ||
                    host.contains("yewtu.be") ||
                    host.contains("nadeko.net")

                if (isVideoPageHost || path.endsWith("/watch")) {
                    val vParam = query.split('&')
                        .firstOrNull { it.startsWith("v=") }
                        ?.substringAfter("v=")
                        ?.substringBefore('#')
                    if (!vParam.isNullOrBlank() && VIDEO_ID_REGEX.matches(vParam)) {
                        return@runCatching vParam
                    }
                    val shortsOrEmbed = path.trim('/').split('/')
                    if (shortsOrEmbed.size >= 2 && shortsOrEmbed[0] in setOf("shorts", "embed", "live")) {
                        return@runCatching shortsOrEmbed[1].takeIf { VIDEO_ID_REGEX.matches(it) }
                    }
                }
                null
            }.getOrNull()
        }

        fun defaultShortTimeoutGet(urlString: String): HttpTextResponse {
            val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 2_500
                readTimeout = 3_500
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
