package com.laguku.installer

import com.laguku.installer.installer.InnerTubeAudioExtractor
import com.laguku.installer.lyrics.HttpTextResponse
import com.laguku.installer.lyrics.YoutubeSubtitleFetcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InnerTubeAudioExtractorTest {

    @Test
    fun matchesCandidateBySpotifyDurationWithinToleranceAndExtractsBestAudioPlusVttCaptions() {
        val searchJson = """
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
                                    "playlistItemData": {"videoId": "liveVersion9"},
                                    "flexColumns": [
                                      {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Laskar Pelangi (Live)"}]}}},
                                      {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Nidji"}, {"text": " • "}, {"text": "5:10"}]}}}
                                    ]
                                  }
                                },
                                {
                                  "musicResponsiveListItemRenderer": {
                                    "playlistItemData": {"videoId": "studioExact1"},
                                    "flexColumns": [
                                      {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Laskar Pelangi"}]}}},
                                      {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Nidji"}, {"text": " • "}, {"text": "3:52"}]}}}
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

        val playerJson = """
            {
              "videoDetails": {
                "videoId": "studioExact1",
                "title": "Laskar Pelangi",
                "author": "Nidji",
                "lengthSeconds": "232"
              },
              "streamingData": {
                "adaptiveFormats": [
                  {"mimeType": "video/mp4; codecs=\"avc1\"", "bitrate": 800000, "url": "https://cdn/vid.mp4"},
                  {"mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": 129000, "url": "https://cdn/audio128.m4a"},
                  {"mimeType": "audio/webm; codecs=\"opus\"", "bitrate": 165000, "url": "https://cdn/audio165.opus"}
                ]
              },
              "captions": {
                "playerCaptionsTracklistRenderer": {
                  "captionTracks": [
                    {"baseUrl": "https://www.youtube.com/api/timedtext?v=studioExact1&lang=en", "languageCode": "en"},
                    {"baseUrl": "https://www.youtube.com/api/timedtext?v=studioExact1&lang=id", "languageCode": "id"}
                  ]
                }
              }
            }
        """.trimIndent()

        val extractor = InnerTubeAudioExtractor { url, _, body ->
            when {
                url.contains("/youtubei/v1/search") -> HttpTextResponse(200, searchJson)
                url.contains("/youtubei/v1/player") && body.contains("ANDROID_MUSIC") -> HttpTextResponse(403, "")
                url.contains("/youtubei/v1/player") && body.contains("IOS") -> HttpTextResponse(200, playerJson)
                else -> HttpTextResponse(404, "")
            }
        }

        // 232,787 ms (3:52.7) matches 3:52 (232,000 ms) within 4000 ms tolerance over 5:10 live version
        val resolved = extractor.resolveAudioStream(
            queryOrUrl = "Nidji - Laskar Pelangi",
            isrc = "IDN010800012",
            targetDurationMs = 232_787L
        )
        assertNotNull(resolved)
        assertEquals("https://cdn/audio165.opus", resolved!!.url)
        assertEquals(165000, resolved.bitrateBps)
        assertEquals("audio/webm", resolved.mimeType)
        assertEquals("innertube:IOS", resolved.sourceInstance)
        assertTrue(resolved.subtitleUrl!!.contains("fmt=vtt"))
        assertTrue(resolved.subtitleUrl!!.contains("lang=id"))
    }

    @Test
    fun parsesSubtitlesFromVttResponse() {
        val vtt = """
            WEBVTT

            00:00:01.000 --> 00:00:04.000
            Mimpi adalah kunci
        """.trimIndent()

        val fetcher = YoutubeSubtitleFetcher { HttpTextResponse(200, vtt) }
        val lines = fetcher.fetchSubtitlesAsLines("https://www.youtube.com/api/timedtext?v=abc&fmt=vtt")
        assertEquals(1, lines.size)
        assertEquals(1000L, lines[0].timestampMs)
        assertEquals("Mimpi adalah kunci", lines[0].originalText)
    }
}
