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
import java.util.Base64

enum class SpotifyResourceType(val segment: String) {
    TRACK("track"),
    ALBUM("album"),
    PLAYLIST("playlist")
}

data class SpotifyResourceRef(
    val type: SpotifyResourceType,
    val id: String,
    val canonicalUrl: String
)

data class SpotifyTrackItem(
    val title: String,
    val artist: String,
    val album: String = "",
    val durationMs: Long? = null,
    val coverUrl: String? = null,
    val isrc: String? = null,
    val canonicalUrl: String = ""
) {
    val searchQuery: String
        get() = if (artist.isNotBlank()) "$artist - $title" else title
}

data class SpotifyTrackInfo(
    val title: String,
    val artist: String,
    val thumbnailUrl: String?,
    val canonicalUrl: String
) {
    val searchQuery: String
        get() = if (artist.isNotBlank()) "$artist - $title" else title
}

/**
 * Resolves `spotify.link/...` short links and `open.spotify.com/(track|album|playlist)/...`
 * into track lists via keyless embed `__NEXT_DATA__` scraping (with `oEmbed` fallback)
 * or optional Spotify Web API client-credentials for official `ISRC` metadata.
 */
class SpotifyLinkResolver(
    private val httpGet: (String) -> HttpTextResponse = ::defaultBrowserLikeGet,
    private val httpPost: (String, Map<String, String>, String) -> HttpTextResponse = ::defaultPost,
    private val httpAuthorizedGet: (String, String) -> HttpTextResponse = ::defaultAuthorizedGet,
    private val redirectResolver: (String) -> String = ::resolveRedirects
) {

    fun resolveTracks(
        url: String,
        clientId: String? = null,
        clientSecret: String? = null
    ): List<SpotifyTrackItem> {
        val ref = parseResourceRef(url) ?: return emptyList()

        if (!clientId.isNullOrBlank() && !clientSecret.isNullOrBlank()) {
            val apiTracks = resolveViaWebApi(ref, clientId.trim(), clientSecret.trim())
            if (apiTracks.isNotEmpty()) return apiTracks
        }

        val embedTracks = resolveViaEmbedNextData(ref)
        if (embedTracks.isNotEmpty()) return embedTracks

        if (ref.type == SpotifyResourceType.TRACK) {
            val fallback = resolveSingleViaOembed(ref.canonicalUrl)
            if (fallback != null) return listOf(fallback)
        }
        return emptyList()
    }

    fun resolveTrack(url: String): SpotifyTrackInfo? {
        val first = resolveTracks(url).firstOrNull() ?: return null
        return SpotifyTrackInfo(
            title = first.title,
            artist = first.artist,
            thumbnailUrl = first.coverUrl,
            canonicalUrl = first.canonicalUrl.ifBlank { normalizeTrackUrl(url) }
        )
    }

    fun parseResourceRef(input: String): SpotifyResourceRef? {
        val trimmed = input.trim()
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) return null

        val expanded = if (isShortSpotifyUrl(trimmed)) {
            redirectResolver(trimmed)
        } else {
            trimmed
        }

        return runCatching {
            val parsed = URL(expanded)
            val host = parsed.host.lowercase()
            if (host != "open.spotify.com" && host != "play.spotify.com") return@runCatching null
            val match = RESOURCE_PATH_REGEX.matchEntire(parsed.path.orEmpty()) ?: return@runCatching null
            val typeStr = match.groupValues[1].lowercase()
            val id = match.groupValues[2]
            val type = SpotifyResourceType.entries.firstOrNull { it.segment == typeStr }
                ?: return@runCatching null
            SpotifyResourceRef(
                type = type,
                id = id,
                canonicalUrl = "https://open.spotify.com/${type.segment}/$id"
            )
        }.getOrNull()
    }

    internal fun parseNextDataFromEmbedHtml(
        html: String,
        ref: SpotifyResourceRef
    ): List<SpotifyTrackItem> {
        val match = NEXT_DATA_REGEX.find(html) ?: return emptyList()
        val jsonText = match.groupValues[1].trim()
        if (jsonText.isEmpty()) return emptyList()

        return runCatching {
            val root = JSONObject(jsonText)
            val entity = root.optJSONObject("props")
                ?.optJSONObject("pageProps")
                ?.optJSONObject("state")
                ?.optJSONObject("data")
                ?.optJSONObject("entity")
                ?: return@runCatching emptyList()

            val entityCover = extractCoverUrl(entity)
            val entityName = entity.optString("name", entity.optString("title", "")).trim()

            when (ref.type) {
                SpotifyResourceType.TRACK -> {
                    val title = entityName.ifEmpty { return@runCatching emptyList() }
                    val artist = extractArtistsString(entity)
                    val durationMs = entity.optLong("duration", -1L).takeIf { it > 0L }
                    val album = entity.optJSONObject("albumOfTrack")?.optString("name", "").orEmpty()
                    val isrc = entity.optJSONObject("external_ids")?.optString("isrc", "")
                        ?.takeIf { it.isNotBlank() }
                    listOf(
                        SpotifyTrackItem(
                            title = title,
                            artist = artist,
                            album = album,
                            durationMs = durationMs,
                            coverUrl = entityCover,
                            isrc = isrc,
                            canonicalUrl = ref.canonicalUrl
                        )
                    )
                }
                SpotifyResourceType.ALBUM, SpotifyResourceType.PLAYLIST -> {
                    val albumLabel = if (ref.type == SpotifyResourceType.ALBUM) entityName else ""
                    val list = entity.optJSONArray("trackList")
                        ?: entity.optJSONObject("tracks")?.optJSONArray("items")
                        ?: return@runCatching emptyList()
                    parseEmbedTrackArray(list, albumLabel, entityCover)
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun parseEmbedTrackArray(
        array: JSONArray,
        defaultAlbum: String,
        defaultCover: String?
    ): List<SpotifyTrackItem> {
        val items = ArrayList<SpotifyTrackItem>(array.length())
        for (i in 0 until array.length()) {
            val rawItem = array.optJSONObject(i) ?: continue
            val trackObj = rawItem.optJSONObject("track") ?: rawItem
            val title = trackObj.optString("title", trackObj.optString("name", "")).trim()
            if (title.isEmpty()) continue

            val subtitleArtist = trackObj.optString("subtitle", "").trim()
            val artist = extractArtistsString(trackObj).ifBlank { subtitleArtist }
            val durationMs = trackObj.optLong("duration", trackObj.optLong("duration_ms", -1L))
                .takeIf { it > 0L }
            val album = trackObj.optJSONObject("album")?.optString("name", "")
                ?.takeIf { it.isNotBlank() }
                ?: defaultAlbum
            val cover = extractCoverUrl(trackObj) ?: defaultCover
            val isrc = trackObj.optJSONObject("external_ids")?.optString("isrc", "")
                ?.takeIf { it.isNotBlank() }
            val uriId = trackObj.optString("uri", "")
                .substringAfterLast(':')
                .takeIf { it.isNotBlank() }
                ?: trackObj.optString("uid", "").takeIf { it.isNotBlank() }
            val canonical = if (uriId != null && uriId.length >= 10) {
                "https://open.spotify.com/track/$uriId"
            } else {
                ""
            }

            items.add(
                SpotifyTrackItem(
                    title = title,
                    artist = artist,
                    album = album,
                    durationMs = durationMs,
                    coverUrl = cover,
                    isrc = isrc,
                    canonicalUrl = canonical
                )
            )
        }
        return items
    }

    private fun resolveViaEmbedNextData(ref: SpotifyResourceRef): List<SpotifyTrackItem> {
        return runCatching {
            val embedUrl = "https://open.spotify.com/embed/${ref.type.segment}/${ref.id}"
            val resp = httpGet(embedUrl)
            if (resp.statusCode !in 200..299 || resp.body.isBlank()) return@runCatching emptyList()
            parseNextDataFromEmbedHtml(resp.body, ref)
        }.getOrDefault(emptyList())
    }

    private fun resolveViaWebApi(
        ref: SpotifyResourceRef,
        clientId: String,
        clientSecret: String
    ): List<SpotifyTrackItem> {
        return runCatching {
            val creds = Base64.getEncoder()
                .encodeToString("$clientId:$clientSecret".toByteArray(StandardCharsets.UTF_8))
            val tokenResp = httpPost(
                "https://accounts.spotify.com/api/token",
                mapOf(
                    "Authorization" to "Basic $creds",
                    "Content-Type" to "application/x-www-form-urlencoded"
                ),
                "grant_type=client_credentials"
            )
            if (tokenResp.statusCode !in 200..299 || tokenResp.body.isBlank()) return@runCatching emptyList()
            val token = JSONObject(tokenResp.body).optString("access_token", "").trim()
            if (token.isEmpty()) return@runCatching emptyList()

            when (ref.type) {
                SpotifyResourceType.TRACK -> {
                    val resp = httpAuthorizedGet("https://api.spotify.com/v1/tracks/${ref.id}", token)
                    if (resp.statusCode !in 200..299) return@runCatching emptyList()
                    val track = JSONObject(resp.body)
                    listOfNotNull(parseWebApiTrack(track, null, null))
                }
                SpotifyResourceType.ALBUM -> {
                    val resp = httpAuthorizedGet("https://api.spotify.com/v1/albums/${ref.id}", token)
                    if (resp.statusCode !in 200..299) return@runCatching emptyList()
                    val albumJson = JSONObject(resp.body)
                    val albumName = albumJson.optString("name", "")
                    val albumCover = albumJson.optJSONArray("images")?.optJSONObject(0)
                        ?.optString("url", "")?.takeIf { it.isNotBlank() }
                    val items = albumJson.optJSONObject("tracks")?.optJSONArray("items")
                        ?: return@runCatching emptyList()
                    val out = ArrayList<SpotifyTrackItem>(items.length())
                    for (i in 0 until items.length()) {
                        val obj = items.optJSONObject(i) ?: continue
                        parseWebApiTrack(obj, albumName, albumCover)?.let { out.add(it) }
                    }
                    out
                }
                SpotifyResourceType.PLAYLIST -> {
                    val resp = httpAuthorizedGet(
                        "https://api.spotify.com/v1/playlists/${ref.id}/tracks?limit=50",
                        token
                    )
                    if (resp.statusCode !in 200..299) return@runCatching emptyList()
                    val items = JSONObject(resp.body).optJSONArray("items")
                        ?: return@runCatching emptyList()
                    val out = ArrayList<SpotifyTrackItem>(items.length())
                    for (i in 0 until items.length()) {
                        val trackObj = items.optJSONObject(i)?.optJSONObject("track") ?: continue
                        parseWebApiTrack(trackObj, null, null)?.let { out.add(it) }
                    }
                    out
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun parseWebApiTrack(
        track: JSONObject,
        fallbackAlbum: String?,
        fallbackCover: String?
    ): SpotifyTrackItem? {
        val title = track.optString("name", "").trim()
        if (title.isEmpty()) return null
        val artist = extractArtistsString(track)
        val albumObj = track.optJSONObject("album")
        val album = albumObj?.optString("name", "")?.takeIf { it.isNotBlank() } ?: fallbackAlbum.orEmpty()
        val cover = albumObj?.optJSONArray("images")?.optJSONObject(0)
            ?.optString("url", "")?.takeIf { it.isNotBlank() }
            ?: fallbackCover
        val durationMs = track.optLong("duration_ms", -1L).takeIf { it > 0L }
        val isrc = track.optJSONObject("external_ids")?.optString("isrc", "")
            ?.takeIf { it.isNotBlank() }
        val id = track.optString("id", "").trim()
        val canonical = if (id.isNotEmpty()) "https://open.spotify.com/track/$id" else ""
        return SpotifyTrackItem(
            title = title,
            artist = artist,
            album = album,
            durationMs = durationMs,
            coverUrl = cover,
            isrc = isrc,
            canonicalUrl = canonical
        )
    }

    private fun resolveSingleViaOembed(canonicalUrl: String): SpotifyTrackItem? {
        return runCatching {
            val encoded = URLEncoder.encode(canonicalUrl, StandardCharsets.UTF_8.name())
            val oembedUrl = "https://open.spotify.com/oembed?url=$encoded"
            val resp = httpGet(oembedUrl)
            if (resp.statusCode !in 200..299 || resp.body.isBlank()) return@runCatching null

            val json = JSONObject(resp.body)
            val rawTitle = json.optString("title", "").trim()
            if (rawTitle.isEmpty()) return@runCatching null

            val authorName = json.optString("author_name", "").trim()
            val thumbnailUrl = json.optString("thumbnail_url", "").trim().takeIf { it.isNotEmpty() }
            val (artist, title) = extractArtistAndTitle(rawTitle, authorName)

            SpotifyTrackItem(
                title = title,
                artist = artist,
                coverUrl = thumbnailUrl,
                canonicalUrl = canonicalUrl
            )
        }.getOrNull()
    }

    private fun extractArtistsString(obj: JSONObject): String {
        val artists = obj.optJSONArray("artists") ?: return ""
        val names = ArrayList<String>(artists.length())
        for (i in 0 until artists.length()) {
            val name = artists.optJSONObject(i)?.optString("name", "")?.trim().orEmpty()
            if (name.isNotEmpty()) names.add(name)
        }
        return names.joinToString(", ")
    }

    private fun extractCoverUrl(obj: JSONObject): String? {
        val visualImages = obj.optJSONObject("visualIdentity")?.optJSONArray("image")
        if (visualImages != null && visualImages.length() > 0) {
            val lastUrl = visualImages.optJSONObject(visualImages.length() - 1)?.optString("url", "")
            if (!lastUrl.isNullOrBlank()) return lastUrl
        }
        val coverSources = obj.optJSONObject("coverArt")?.optJSONArray("sources")
        if (coverSources != null && coverSources.length() > 0) {
            val firstUrl = coverSources.optJSONObject(0)?.optString("url", "")
            if (!firstUrl.isNullOrBlank()) return firstUrl
        }
        return null
    }

    private fun extractArtistAndTitle(rawTitle: String, authorName: String): Pair<String, String> {
        if (authorName.isNotEmpty()) return authorName to rawTitle
        val songByMarker = " - song and lyrics by "
        val songMarker = " - song by "
        return when {
            rawTitle.contains(songByMarker, ignoreCase = true) -> {
                val idx = rawTitle.indexOf(songByMarker, ignoreCase = true)
                rawTitle.substring(idx + songByMarker.length).trim() to rawTitle.substring(0, idx).trim()
            }
            rawTitle.contains(songMarker, ignoreCase = true) -> {
                val idx = rawTitle.indexOf(songMarker, ignoreCase = true)
                rawTitle.substring(idx + songMarker.length).trim() to rawTitle.substring(0, idx).trim()
            }
            else -> "" to rawTitle
        }
    }

    companion object {
        const val KEY_SPOTIFY_CLIENT_ID = "spotify_client_id"
        const val KEY_SPOTIFY_CLIENT_SECRET = "spotify_client_secret"

        private val RESOURCE_PATH_REGEX =
            Regex("""^(?:/intl-[a-z]{2})?/(track|album|playlist)/([A-Za-z0-9]{10,}).*$""")
        private val TRACK_PATH_REGEX =
            Regex("""^(?:/intl-[a-z]{2})?/track/([A-Za-z0-9]{10,}).*$""")
        private val NEXT_DATA_REGEX =
            Regex("""<script[^>]*id="__NEXT_DATA__"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)

        fun isSpotifyUrl(input: String): Boolean {
            val trimmed = input.trim()
            if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) return false
            if (isShortSpotifyUrl(trimmed)) return true
            return runCatching {
                val parsed = URL(trimmed)
                val host = parsed.host.lowercase()
                (host == "open.spotify.com" || host == "play.spotify.com") &&
                    RESOURCE_PATH_REGEX.matches(parsed.path.orEmpty())
            }.getOrDefault(false)
        }

        fun isSpotifyTrackUrl(input: String): Boolean {
            val trimmed = input.trim()
            if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) return false
            return runCatching {
                val parsed = URL(trimmed)
                val host = parsed.host.lowercase()
                (host == "open.spotify.com" || host == "play.spotify.com") &&
                    TRACK_PATH_REGEX.matches(parsed.path.orEmpty())
            }.getOrDefault(false)
        }

        private fun isShortSpotifyUrl(url: String): Boolean {
            return runCatching {
                URL(url).host.lowercase() == "spotify.link"
            }.getOrDefault(false)
        }

        fun normalizeTrackUrl(url: String): String {
            val trimmed = url.trim()
            return runCatching {
                val parsed = URL(trimmed)
                val match = TRACK_PATH_REGEX.matchEntire(parsed.path.orEmpty())
                val trackId = match?.groupValues?.getOrNull(1)
                if (!trackId.isNullOrBlank()) {
                    "https://open.spotify.com/track/$trackId"
                } else {
                    trimmed.substringBefore('?').substringBefore('#')
                }
            }.getOrDefault(trimmed.substringBefore('?').substringBefore('#'))
        }

        fun defaultAuthorizedGet(urlString: String, bearerToken: String): HttpTextResponse {
            val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5_000
                readTimeout = 6_000
                setRequestProperty("Authorization", "Bearer $bearerToken")
                setRequestProperty("Accept", "application/json")
            }
            return try {
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.let {
                    BufferedReader(InputStreamReader(it, StandardCharsets.UTF_8)).use { r -> r.readText() }
                }.orEmpty()
                HttpTextResponse(status, body)
            } finally {
                conn.disconnect()
            }
        }

        fun defaultBrowserLikeGet(urlString: String): HttpTextResponse {
            val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 6_000
                readTimeout = 7_000
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
                )
            }
            return try {
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.let {
                    BufferedReader(InputStreamReader(it, StandardCharsets.UTF_8)).use { r -> r.readText() }
                }.orEmpty()
                HttpTextResponse(status, body)
            } finally {
                conn.disconnect()
            }
        }

        fun defaultPost(urlString: String, headers: Map<String, String>, body: String): HttpTextResponse {
            val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 6_000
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

        fun resolveRedirects(urlString: String): String {
            var current = urlString
            repeat(5) {
                val next = runCatching {
                    val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        instanceFollowRedirects = false
                        connectTimeout = 5_000
                        readTimeout = 5_000
                        setRequestProperty("User-Agent", "Mozilla/5.0")
                    }
                    try {
                        val code = conn.responseCode
                        if (code in 300..399) conn.getHeaderField("Location") else null
                    } finally {
                        conn.disconnect()
                    }
                }.getOrNull() ?: return current
                current = URL(URL(current), next).toString()
            }
            return current
        }
    }
}
