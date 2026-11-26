package com.laguku.installer.installer

import com.laguku.installer.lyrics.HttpTextResponse
import org.json.JSONObject
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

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
 * Resolves `open.spotify.com/track/...` share links (including `?si=` and `/intl-xx/`)
 * into clean artist & title metadata using Spotify's keyless public oEmbed endpoint.
 */
class SpotifyLinkResolver(
    private val httpGet: (String) -> HttpTextResponse = FullAudioResolver::defaultShortTimeoutGet
) {

    fun resolveTrack(url: String): SpotifyTrackInfo? {
        if (!isSpotifyTrackUrl(url)) return null
        val canonicalUrl = normalizeTrackUrl(url)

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
            SpotifyTrackInfo(
                title = title,
                artist = artist,
                thumbnailUrl = thumbnailUrl,
                canonicalUrl = canonicalUrl
            )
        }.getOrNull()
    }

    private fun extractArtistAndTitle(rawTitle: String, authorName: String): Pair<String, String> {
        if (authorName.isNotEmpty()) {
            return authorName to rawTitle
        }
        val songByMarker = " - song and lyrics by "
        val songMarker = " - song by "
        return when {
            rawTitle.contains(songByMarker, ignoreCase = true) -> {
                val idx = rawTitle.indexOf(songByMarker, ignoreCase = true)
                val title = rawTitle.substring(0, idx).trim()
                val artist = rawTitle.substring(idx + songByMarker.length).trim()
                artist to title
            }
            rawTitle.contains(songMarker, ignoreCase = true) -> {
                val idx = rawTitle.indexOf(songMarker, ignoreCase = true)
                val title = rawTitle.substring(0, idx).trim()
                val artist = rawTitle.substring(idx + songMarker.length).trim()
                artist to title
            }
            else -> "" to rawTitle
        }
    }

    companion object {
        private val TRACK_PATH_REGEX = Regex("""^(?:/intl-[a-z]{2})?/track/([A-Za-z0-9]{10,}).*$""")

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
    }
}
