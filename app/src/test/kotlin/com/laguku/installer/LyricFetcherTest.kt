package com.laguku.installer

import com.laguku.installer.lyrics.HttpTextResponse
import com.laguku.installer.lyrics.LyricFetcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricFetcherTest {

    @Test
    fun fetchesSingleTrackAndSearchesFromLrclibApi() {
        var capturedUrl = ""
        val fetcher = LyricFetcher(
            baseUrl = "https://lrclib.net",
            httpGet = { url ->
                capturedUrl = url
                when {
                    url.contains("/api/get") -> HttpTextResponse(
                        200,
                        """
                        {
                          "id": 42,
                          "trackName": "Spring Day",
                          "artistName": "Artist",
                          "albumName": "Album",
                          "duration": 274.5,
                          "plainLyrics": "Plain",
                          "syncedLyrics": "[00:10.00] 보고 싶다"
                        }
                        """.trimIndent()
                    )
                    url.contains("/api/search") -> HttpTextResponse(
                        200,
                        """
                        [
                          {
                            "id": 99,
                            "trackName": "Night",
                            "artistName": "Laguku",
                            "albumName": "Single",
                            "duration": 200,
                            "plainLyrics": null,
                            "syncedLyrics": "[00:05.00] Hello"
                          }
                        ]
                        """.trimIndent()
                    )
                    else -> HttpTextResponse(404, "")
                }
            }
        )

        val track = fetcher.fetchByMetadata("Spring Day", "Artist", "Album", 275)
        assertNotNull(track)
        assertTrue(capturedUrl.contains("track_name=Spring+Day"))
        assertEquals(42L, track!!.id)
        assertEquals("[00:10.00] 보고 싶다", track.syncedLyrics)

        val searchResults = fetcher.search("Night")
        assertEquals(1, searchResults.size)
        assertEquals(99L, searchResults[0].id)
        assertNull(searchResults[0].plainLyrics)
    }

    @Test
    fun parsesRawLrcWithMultipleTimestampsAndWordTokens() {
        val raw = """
            [ti:Test Song]
            [ar:Test Artist]
            [00:14.20] <00:14.20> 너의 <00:14.85> 목소리가 <00:15.60> 들려
            [00:30.00][01:00.50] Chorus line
        """.trimIndent()

        val parsed = LyricFetcher.parseRawLrc(raw)
        assertEquals(3, parsed.size)

        assertEquals(14200L, parsed[0].timestampMs)
        assertEquals("너의 목소리가 들려", parsed[0].originalText)
        assertEquals(3, parsed[0].wordTokens.size)
        assertEquals(14850L, parsed[0].wordTokens[1].timestampMs)

        assertEquals(30000L, parsed[1].timestampMs)
        assertEquals("Chorus line", parsed[1].originalText)
        assertEquals(60500L, parsed[2].timestampMs)
        assertEquals("Chorus line", parsed[2].originalText)
    }
}
