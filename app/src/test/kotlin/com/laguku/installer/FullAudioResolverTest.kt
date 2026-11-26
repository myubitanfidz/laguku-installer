package com.laguku.installer

import com.laguku.installer.installer.FullAudioResolver
import com.laguku.installer.installer.InnerTubeAudioExtractor
import com.laguku.installer.lyrics.HttpTextResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class FullAudioResolverTest {

    @Test
    fun extractsVideoIdsFromYoutubeMusicAndShortUrls() {
        assertEquals("dQw4w9WgXcQ", FullAudioResolver.extractVideoId("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", FullAudioResolver.extractVideoId("https://music.youtube.com/watch?v=dQw4w9WgXcQ&si=abc"))
        assertEquals("dQw4w9WgXcQ", FullAudioResolver.extractVideoId("https://youtu.be/dQw4w9WgXcQ?t=10"))
        assertEquals("dQw4w9WgXcQ", FullAudioResolver.extractVideoId("/watch?v=dQw4w9WgXcQ"))
        assertNull(FullAudioResolver.extractVideoId("https://cdn.example.com/tracks/song.flac"))
    }

    @Test
    fun rotatesHealthyPipedInstanceAndPicksHighestBitrateAudio() {
        val resolver = FullAudioResolver(
            pipedInstances = listOf("https://dead.piped", "https://healthy.piped"),
            invidiousInstances = listOf("https://unused.inv"),
            innerTubeExtractor = null,
            httpGet = { url ->
                when {
                    url.startsWith("https://dead.piped") -> throw IOException("timeout")
                    url.startsWith("https://healthy.piped/search") -> HttpTextResponse(
                        200,
                        """{"items":[{"url":"/watch?v=abcDEF12345","title":"Night Song"}]}"""
                    )
                    url == "https://healthy.piped/streams/abcDEF12345" -> HttpTextResponse(
                        200,
                        """
                        {
                          "title": "Night Song",
                          "uploader": "Laguku Artist",
                          "duration": 215,
                          "audioStreams": [
                            {"url": "https://cdn.example/low.m4a", "mimeType": "audio/mp4", "bitrate": 48000, "videoOnly": false},
                            {"url": "https://cdn.example/high.opus", "mimeType": "audio/webm", "bitrate": 160000, "videoOnly": false}
                          ]
                        }
                        """.trimIndent()
                    )
                    else -> HttpTextResponse(404, "")
                }
            }
        )

        val resolved = resolver.resolveFullAudioStream("Laguku Artist - Night Song")
        assertNotNull(resolved)
        assertEquals("https://cdn.example/high.opus", resolved!!.url)
        assertEquals(160000, resolved.bitrateBps)
        assertEquals(215L, resolved.durationSeconds)
        assertEquals("https://healthy.piped", resolved.sourceInstance)
    }

    @Test
    fun fallsOverToInvidiousWhenAllPipedFailAndReturnsNullWhenAllOffline() {
        val invidiousResolver = FullAudioResolver(
            pipedInstances = listOf("https://down.piped"),
            invidiousInstances = listOf("https://broken.inv", "https://good.inv"),
            innerTubeExtractor = null,
            httpGet = { url ->
                when {
                    url.startsWith("https://down.piped") -> HttpTextResponse(503, "")
                    url.startsWith("https://broken.inv") -> HttpTextResponse(500, "err")
                    url == "https://good.inv/api/v1/videos/xyz12345678" -> HttpTextResponse(
                        200,
                        """
                        {
                          "title": "Full Track",
                          "author": "Singer",
                          "lengthSeconds": 240,
                          "adaptiveFormats": [
                            {"type": "video/mp4", "url": "https://cdn/vid.mp4", "bitrate": "900000"},
                            {"type": "audio/mp4; codecs=\"mp4a.40.2\"", "url": "https://cdn/audio128.m4a", "bitrate": "128000"},
                            {"type": "audio/webm; codecs=\"opus\"", "url": "https://cdn/audio160.opus", "bitrate": "160000"}
                          ]
                        }
                        """.trimIndent()
                    )
                    else -> HttpTextResponse(404, "")
                }
            }
        )

        val invResult = invidiousResolver.resolveFullAudioStream("https://music.youtube.com/watch?v=xyz12345678")
        assertNotNull(invResult)
        assertEquals("https://cdn/audio160.opus", invResult!!.url)
        assertEquals(160000, invResult.bitrateBps)
        assertEquals("audio/webm", invResult.mimeType)

        val offlineResolver = FullAudioResolver(
            pipedInstances = listOf("https://down.piped"),
            invidiousInstances = listOf("https://down.inv"),
            innerTubeExtractor = null,
            httpGet = { throw IOException("offline") }
        )
        assertNull(offlineResolver.resolveFullAudioStream("Any Song"))
    }

    @Test
    fun prioritizesCustomBackendUrlAndExtractsActionSendSharedText() {
        val visited = ArrayList<String>()
        val customFirstResolver = FullAudioResolver(
            pipedInstances = listOf("https://default.piped"),
            invidiousInstances = listOf("https://default.inv"),
            customBackendUrl = "https://custom.laguku.local/",
            innerTubeExtractor = null,
            httpGet = { url ->
                visited.add(url)
                when (url) {
                    "https://custom.laguku.local/streams/dQw4w9WgXcQ" -> HttpTextResponse(
                        200,
                        """
                        {
                          "title": "Custom Stream",
                          "uploader": "Custom Artist",
                          "duration": 195,
                          "audioStreams": [
                            {"url": "https://custom.laguku.local/audio.m4a", "mimeType": "audio/mp4", "bitrate": 256000}
                          ]
                        }
                        """.trimIndent()
                    )
                    else -> HttpTextResponse(500, "")
                }
            }
        )

        val res = customFirstResolver.resolveFullAudioStream("https://youtu.be/dQw4w9WgXcQ")
        assertNotNull(res)
        assertEquals("https://custom.laguku.local/audio.m4a", res!!.url)
        assertEquals("https://custom.laguku.local", res.sourceInstance)
        assertEquals(emptyList<String>(), visited.filterNot { it.startsWith("https://custom.laguku.local") })

        assertEquals(
            "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
            FullAudioResolver.extractSharedQuery("Dengarkan ini di YouTube Music: https://music.youtube.com/watch?v=dQw4w9WgXcQ")
        )
        assertEquals(
            "Nidji - Laskar Pelangi",
            FullAudioResolver.extractSharedQuery("  Nidji - Laskar Pelangi  ")
        )
        assertNull(FullAudioResolver.extractSharedQuery("   "))
    }

    @Test
    fun parsesPrivateYtDlpJsonBackendAndPipedSubtitlesUrl() {
        val ytDlpResolver = FullAudioResolver(
            pipedInstances = listOf("https://unused.piped"),
            invidiousInstances = listOf("https://unused.inv"),
            customBackendUrl = "https://ytdlp.myserver.local",
            innerTubeExtractor = null,
            httpGet = { url ->
                when {
                    url.startsWith("https://ytdlp.myserver.local/resolve?q=") -> HttpTextResponse(
                        200,
                        """
                        {
                          "audioUrl": "https://ytdlp.myserver.local/media/track.opus",
                          "title": "Laskar Pelangi",
                          "artist": "Nidji",
                          "subtitleUrl": "https://ytdlp.myserver.local/subs/track.vtt"
                        }
                        """.trimIndent()
                    )
                    else -> HttpTextResponse(404, "")
                }
            }
        )

        val ytDlpStream = ytDlpResolver.resolveFullAudioStream("Nidji - Laskar Pelangi")
        assertNotNull(ytDlpStream)
        assertEquals("https://ytdlp.myserver.local/media/track.opus", ytDlpStream!!.url)
        assertEquals("https://ytdlp.myserver.local/subs/track.vtt", ytDlpStream.subtitleUrl)
        assertEquals("Nidji", ytDlpStream.artist)

        val pipedSubResolver = FullAudioResolver(
            pipedInstances = listOf("https://piped.test"),
            invidiousInstances = emptyList(),
            innerTubeExtractor = null,
            httpGet = { url ->
                when (url) {
                    "https://piped.test/streams/dQw4w9WgXcQ" -> HttpTextResponse(
                        200,
                        """
                        {
                          "title": "Song",
                          "uploader": "Artist",
                          "duration": 200,
                          "audioStreams": [{"url": "https://cdn/audio.m4a", "mimeType": "audio/mp4", "bitrate": 128000}],
                          "subtitles": [
                            {"code": "ja", "url": "https://cdn/ja.vtt"},
                            {"code": "id", "url": "https://cdn/id.vtt"}
                          ]
                        }
                        """.trimIndent()
                    )
                    else -> HttpTextResponse(404, "")
                }
            }
        )

        val pipedResult = pipedSubResolver.resolveFullAudioStream("https://youtu.be/dQw4w9WgXcQ")
        assertNotNull(pipedResult)
        assertEquals("https://cdn/id.vtt", pipedResult!!.subtitleUrl)
    }

    @Test
    fun prioritizesInnerTubeExtractorBeforeCustomBackendAndPiped() {
        val fallbackCalls = ArrayList<String>()
        val mockInnerTube = InnerTubeAudioExtractor { url, _, _ ->
            when {
                url.contains("/youtubei/v1/player") -> HttpTextResponse(
                    200,
                    """
                    {
                      "videoDetails": {"title": "Native Song", "author": "Artist", "lengthSeconds": "180"},
                      "streamingData": {
                        "adaptiveFormats": [
                          {"mimeType": "audio/mp4", "bitrate": 130000, "url": "https://googlevideo/native.m4a"}
                        ]
                      }
                    }
                    """.trimIndent()
                )
                else -> HttpTextResponse(404, "")
            }
        }
        val resolver = FullAudioResolver(
            pipedInstances = listOf("https://piped.test"),
            invidiousInstances = listOf("https://inv.test"),
            customBackendUrl = "https://custom.test",
            innerTubeExtractor = mockInnerTube,
            httpGet = { url ->
                fallbackCalls.add(url)
                HttpTextResponse(500, "")
            }
        )

        val stream = resolver.resolveFullAudioStream("https://youtu.be/dQw4w9WgXcQ")
        assertNotNull(stream)
        assertEquals("https://googlevideo/native.m4a", stream!!.url)
        assertTrue(stream.sourceInstance.startsWith("innertube:"))
        assertEquals(0, fallbackCalls.size)
    }
}
