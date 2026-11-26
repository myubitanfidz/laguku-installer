package com.laguku.installer

import com.laguku.installer.installer.SpotifyLinkResolver
import com.laguku.installer.installer.SpotifyResourceType
import com.laguku.installer.lyrics.HttpTextResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyLinkResolverTest {

    @Test
    fun detectsShortLinksTracksAlbumsAndPlaylists() {
        assertTrue(SpotifyLinkResolver.isSpotifyUrl("https://spotify.link/XyZ123AbC"))
        assertTrue(SpotifyLinkResolver.isSpotifyUrl("https://open.spotify.com/intl-id/track/4cOdK2wGLETKBW3PvgPWqT?si=8f92"))
        assertTrue(SpotifyLinkResolver.isSpotifyUrl("https://open.spotify.com/album/6akEvsycLGftJxYudPjMQK?si=abc"))
        assertTrue(SpotifyLinkResolver.isSpotifyUrl("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M"))
        assertFalse(SpotifyLinkResolver.isSpotifyUrl("Nidji - Laskar Pelangi"))

        val resolver = SpotifyLinkResolver(
            redirectResolver = { "https://open.spotify.com/album/6akEvsycLGftJxYudPjMQK?si=share" }
        )
        val ref = resolver.parseResourceRef("https://spotify.link/XyZ123AbC")
        assertNotNull(ref)
        assertEquals(SpotifyResourceType.ALBUM, ref!!.type)
        assertEquals("6akEvsycLGftJxYudPjMQK", ref.id)
    }

    @Test
    fun parsesNextDataEmbedHtmlForTrackAlbumAndPlaylistWithoutApiKey() {
        val trackHtml = """
            <html><body>
            <script id="__NEXT_DATA__" type="application/json">
            {
              "props": {
                "pageProps": {
                  "state": {
                    "data": {
                      "entity": {
                        "name": "Laskar Pelangi",
                        "duration": 232787,
                        "artists": [{"name": "Nidji"}],
                        "visualIdentity": {
                          "image": [{"url": "https://i.scdn.co/image/largecover"}]
                        }
                      }
                    }
                  }
                }
              }
            }
            </script>
            </body></html>
        """.trimIndent()

        val albumHtml = """
            <html><body>
            <script id="__NEXT_DATA__" type="application/json">
            {
              "props": {
                "pageProps": {
                  "state": {
                    "data": {
                      "entity": {
                        "name": "Manifestasi Hati",
                        "coverArt": {"sources": [{"url": "https://i.scdn.co/image/albumcover"}]},
                        "trackList": [
                          {"title": "Teman Sejati", "subtitle": "Nidji", "duration": 206657, "uri": "spotify:track:111111111111"},
                          {"title": "La La Song", "subtitle": "Nidji", "duration": 195000, "uri": "spotify:track:222222222222"}
                        ]
                      }
                    }
                  }
                }
              }
            }
            </script>
            </body></html>
        """.trimIndent()

        val resolver = SpotifyLinkResolver(
            httpGet = { url ->
                when (url) {
                    "https://open.spotify.com/embed/track/4cOdK2wGLETKBW3PvgPWqT" -> HttpTextResponse(200, trackHtml)
                    "https://open.spotify.com/embed/album/6akEvsycLGftJxYudPjMQK" -> HttpTextResponse(200, albumHtml)
                    "https://open.spotify.com/embed/playlist/37i9dQZF1DXcBWIGoYBM5M" -> HttpTextResponse(200, albumHtml)
                    else -> HttpTextResponse(404, "")
                }
            }
        )

        val single = resolver.resolveTracks("https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT?si=1")
        assertEquals(1, single.size)
        assertEquals("Laskar Pelangi", single[0].title)
        assertEquals("Nidji", single[0].artist)
        assertEquals(232787L, single[0].durationMs)
        assertEquals("https://i.scdn.co/image/largecover", single[0].coverUrl)

        val albumTracks = resolver.resolveTracks("https://open.spotify.com/album/6akEvsycLGftJxYudPjMQK")
        assertEquals(2, albumTracks.size)
        assertEquals("Teman Sejati", albumTracks[0].title)
        assertEquals("Manifestasi Hati", albumTracks[0].album)
        assertEquals(206657L, albumTracks[0].durationMs)
        assertEquals("https://open.spotify.com/track/111111111111", albumTracks[0].canonicalUrl)

        val playlistTracks = resolver.resolveTracks("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M")
        assertEquals(2, playlistTracks.size)
    }

    @Test
    fun fallsBackToOembedWhenEmbedUnavailableAndSupportsOptionalWebApiIsrc() {
        val oembedResolver = SpotifyLinkResolver(
            httpGet = { url ->
                when {
                    url.contains("/embed/") -> HttpTextResponse(503, "")
                    url.startsWith("https://open.spotify.com/oembed") -> HttpTextResponse(
                        200,
                        """{"title":"Idol","author_name":"YOASOBI","thumbnail_url":"https://i.scdn.co/thumb"}"""
                    )
                    else -> HttpTextResponse(404, "")
                }
            }
        )

        val track = oembedResolver.resolveTrack("https://open.spotify.com/track/11dFghVXANMlKmJXsNCbNl?si=abc")
        assertNotNull(track)
        assertEquals("YOASOBI - Idol", track!!.searchQuery)

        val webApiResolver = SpotifyLinkResolver(
            httpGet = { HttpTextResponse(404, "") },
            httpPost = { url, _, _ ->
                if (url == "https://accounts.spotify.com/api/token") {
                    HttpTextResponse(200, """{"access_token":"tok123"}""")
                } else {
                    HttpTextResponse(400, "")
                }
            },
            httpAuthorizedGet = { url, token ->
                if (token == "tok123" && url == "https://api.spotify.com/v1/tracks/11dFghVXANMlKmJXsNCbNl") {
                    HttpTextResponse(
                        200,
                        """
                        {
                          "id": "11dFghVXANMlKmJXsNCbNl",
                          "name": "Cut To The Feeling",
                          "duration_ms": 207959,
                          "artists": [{"name": "Carly Rae Jepsen"}],
                          "album": {"name": "Cut To The Feeling", "images": [{"url": "https://i.scdn.co/api_cover"}]},
                          "external_ids": {"isrc": "USUM71703861"}
                        }
                        """.trimIndent()
                    )
                } else {
                    HttpTextResponse(404, "")
                }
            }
        )
        val apiTracks = webApiResolver.resolveTracks("https://open.spotify.com/track/11dFghVXANMlKmJXsNCbNl", "cid", "csec")
        assertEquals(1, apiTracks.size)
        assertEquals("USUM71703861", apiTracks[0].isrc)
        assertEquals(207959L, apiTracks[0].durationMs)
        assertEquals("Carly Rae Jepsen", apiTracks[0].artist)

        val offlineApiResolver = SpotifyLinkResolver(
            httpGet = { HttpTextResponse(503, "") },
            httpPost = { _, _, _ -> HttpTextResponse(503, "") },
            httpAuthorizedGet = { _, _ -> HttpTextResponse(503, "") }
        )
        assertEquals(0, offlineApiResolver.resolveTracks("https://open.spotify.com/track/11dFghVXANMlKmJXsNCbNl", "cid", "csec").size)
    }
}
