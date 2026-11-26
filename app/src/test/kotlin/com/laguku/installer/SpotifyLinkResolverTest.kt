package com.laguku.installer

import com.laguku.installer.installer.SpotifyLinkResolver
import com.laguku.installer.lyrics.HttpTextResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyLinkResolverTest {

    @Test
    fun detectsAndNormalizesSpotifyTrackUrlsWithShareParams() {
        val shared = "https://open.spotify.com/intl-id/track/4cOdK2wGLETKBW3PvgPWqT?si=8f92a1b2c3d4"
        assertTrue(SpotifyLinkResolver.isSpotifyTrackUrl(shared))
        assertEquals(
            "https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT",
            SpotifyLinkResolver.normalizeTrackUrl(shared)
        )

        assertTrue(SpotifyLinkResolver.isSpotifyTrackUrl("https://open.spotify.com/track/11dFghVXANMlKmJXsNCbNl?si=abc"))
        assertFalse(SpotifyLinkResolver.isSpotifyTrackUrl("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M"))
        assertFalse(SpotifyLinkResolver.isSpotifyTrackUrl("Nidji - Laskar Pelangi"))
    }

    @Test
    fun parsesSpotifyOembedMetadataAndBuildsArtistTitleQuery() {
        var requestedUrl = ""
        val resolver = SpotifyLinkResolver { url ->
            requestedUrl = url
            HttpTextResponse(
                200,
                """
                {
                  "title": "Laskar Pelangi",
                  "author_name": "Nidji",
                  "thumbnail_url": "https://i.scdn.co/image/ab67616d00001e02abcdef",
                  "type": "rich"
                }
                """.trimIndent()
            )
        }

        val track = resolver.resolveTrack("https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT?si=share123")
        assertNotNull(track)
        assertTrue(requestedUrl.startsWith("https://open.spotify.com/oembed?url="))
        assertEquals("Laskar Pelangi", track!!.title)
        assertEquals("Nidji", track.artist)
        assertEquals("Nidji - Laskar Pelangi", track.searchQuery)
        assertEquals("https://i.scdn.co/image/ab67616d00001e02abcdef", track.thumbnailUrl)

        val fallbackTitleResolver = SpotifyLinkResolver {
            HttpTextResponse(200, """{"title": "Idol - song and lyrics by YOASOBI"}""")
        }
        val parsedFallback = fallbackTitleResolver.resolveTrack("https://open.spotify.com/track/11dFghVXANMlKmJXsNCbNl")
        assertNotNull(parsedFallback)
        assertEquals("YOASOBI", parsedFallback!!.artist)
        assertEquals("Idol", parsedFallback.title)
        assertEquals("YOASOBI - Idol", parsedFallback.searchQuery)

        val failedResolver = SpotifyLinkResolver { HttpTextResponse(404, "") }
        assertNull(failedResolver.resolveTrack("https://open.spotify.com/track/11dFghVXANMlKmJXsNCbNl"))
    }
}
