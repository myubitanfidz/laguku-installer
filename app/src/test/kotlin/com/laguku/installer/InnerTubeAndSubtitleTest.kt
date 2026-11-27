package com.laguku.installer

import com.laguku.installer.installer.InnerTubeAudioExtractor
import com.laguku.installer.lyrics.HttpTextResponse
import com.laguku.installer.lyrics.LyricLineInput
import com.laguku.installer.lyrics.LyricMetadata
import com.laguku.installer.lyrics.ThreeLayerLyricFormatter
import com.laguku.installer.lyrics.YoutubeSubtitleFetcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InnerTubeAndSubtitleTest {

    @Test
    fun innerTubeMatchesDurationAndSelectsHighestBitrateAudioWithVttCaptions() {
        val searchResponse = """
        {
          "contents": {
            "tabbedSearchResultsRenderer": {
              "tabs": [{
                "tabRenderer": {
                  "content": {
                    "sectionListRenderer": {
                      "contents": [{
                        "musicShelfRenderer": {
                          "contents": [
                            {
                              "musicResponsiveListItemRenderer": {
                                "playlistItemData": { "videoId": "wrongLongId" },
                                "flexColumns": [
                                  { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Laskar Pelangi (Live 10m)" }] } } },
                                  { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Nidji" }, { "text": "10:00" }] } } }
                                ]
                              }
                            },
                            {
                              "musicResponsiveListItemRenderer": {
                                "playlistItemData": { "videoId": "exactTrackId" },
                                "flexColumns": [
                                  { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Laskar Pelangi" }] } } },
                                  { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Nidji" }, { "text": "3:51" }] } } }
                                ]
                              }
                            }
                          ]
                        }
                      }]
                    }
                  }
                }
              }]
            }
          }
        }
        """.trimIndent()

        val playerResponse = """
        {
          "videoDetails": {
            "videoId": "exactTrackId",
            "title": "Laskar Pelangi",
            "author": "Nidji",
            "lengthSeconds": "231"
          },
          "streamingData": {
            "adaptiveFormats": [
              { "mimeType": "video/mp4; codecs=\"avc1\"", "bitrate": 900000, "url": "https://cdn.example/video.mp4" },
              { "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": 128000, "url": "https://cdn.example/audio128.m4a" },
              { "mimeType": "audio/webm; codecs=\"opus\"", "bitrate": 165000, "url": "https://cdn.example/audio165.webm" }
            ]
          },
          "captions": {
            "playerCaptionsTracklistRenderer": {
              "captionTracks": [
                { "baseUrl": "https://www.youtube.com/api/timedtext?v=exactTrackId&lang=id", "languageCode": "id" }
              ]
            }
          }
        }
        """.trimIndent()

        val extractor = InnerTubeAudioExtractor { url, _, _ ->
            when {
                url.contains("/youtubei/v1/search") -> HttpTextResponse(200, searchResponse)
                url.contains("/youtubei/v1/player") -> HttpTextResponse(200, playerResponse)
                else -> HttpTextResponse(404, "")
            }
        }

        val resolved = extractor.resolveAudioStream(
            queryOrUrl = "Nidji Laskar Pelangi",
            targetDurationMs = 230_000L
        )
        assertNotNull(resolved)
        assertEquals("https://cdn.example/audio165.webm", resolved!!.url)
        assertEquals(165_000, resolved.bitrateBps)
        assertEquals(231L, resolved.durationSeconds)
        assertTrue(resolved.subtitleUrl!!.contains("fmt=vtt"))
    }

    @Test
    fun webVttSubtitlesConvertIntoThreeLayerLrcAndTtmlSidecar() {
        val sampleVtt = """
            WEBVTT

            00:00:05.000 --> 00:00:09.000
            <c.colorE5E5E5>너의</c> 목소리가 들려

            00:00:09.500 --> 00:00:13.000
            빛나는 별처럼
        """.trimIndent()

        val fetcher = YoutubeSubtitleFetcher { url ->
            if (url.endsWith("fmt=vtt")) HttpTextResponse(200, sampleVtt) else HttpTextResponse(404, "")
        }
        val lines = fetcher.fetchSubtitlesAsLines("https://www.youtube.com/api/timedtext?v=test&fmt=vtt")
        assertEquals(2, lines.size)
        assertEquals(5_000L, lines[0].timestampMs)
        assertEquals("너의 목소리가 들려", lines[0].originalText)

        val translated = listOf(
            LyricLineInput(lines[0].timestampMs, lines[0].originalText, translationId = "Suaramu terdengar"),
            LyricLineInput(lines[1].timestampMs, lines[1].originalText, translationId = "Seperti bintang bersinar")
        )
        val meta = LyricMetadata(title = "Test Song", artist = "Test Artist", album = "Test Album")
        val lrc = ThreeLayerLyricFormatter.formatLrc(
            metadata = meta,
            lines = translated,
            romanizer = { "neoui moksoriga deullyeo" },
            interpolateWordTimestamps = true
        )
        val ttml = ThreeLayerLyricFormatter.formatToTtml(
            metadata = meta,
            lines = translated,
            romanizer = { "neoui moksoriga deullyeo" }
        )

        assertTrue(lrc.contains("[00:05.00] <00:05.00> 너의"))
        assertTrue(lrc.contains("목소리가"))
        assertTrue(lrc.contains("[00:05.00] neoui moksoriga deullyeo"))
        assertTrue(lrc.contains("[00:05.00] Suaramu terdengar"))
        assertTrue(ttml.contains("ttm:role=\"x-roman\""))
        assertTrue(ttml.contains("ttm:role=\"x-translation\""))
        assertTrue(ttml.contains("Suaramu terdengar"))
    }
}
