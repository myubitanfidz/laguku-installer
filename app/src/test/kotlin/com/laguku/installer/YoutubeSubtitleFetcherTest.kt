package com.laguku.installer

import com.laguku.installer.lyrics.HttpTextResponse
import com.laguku.installer.lyrics.LyricFetcher
import com.laguku.installer.lyrics.LyricMetadata
import com.laguku.installer.lyrics.RomanizerEngine
import com.laguku.installer.lyrics.ThreeLayerLyricFormatter
import com.laguku.installer.lyrics.YoutubeSubtitleFetcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class YoutubeSubtitleFetcherTest {

    @Test
    fun parsesWebVttCuesStripsTagsDeduplicatesAndFormatsThreeLayerLrc() {
        val sampleVtt = """
            WEBVTT
            Kind: captions
            Language: ko

            00:00:05.200 --> 00:00:08.500 align:start position:0%
            <c.colorE5E5E5>너의</c> <00:00:06.100><c>목소리</c>

            00:00:08.500 --> 00:00:10.000
            너의 목소리

            00:12.400 --> 00:16.000
            <i>Hello &amp; Stay</i>
        """.trimIndent()

        val lines = LyricFetcher.parseWebVtt(sampleVtt)
        assertEquals(2, lines.size)
        assertEquals(5200L, lines[0].timestampMs)
        assertEquals("너의 목소리", lines[0].originalText)
        assertEquals(12400L, lines[1].timestampMs)
        assertEquals("Hello & Stay", lines[1].originalText)

        val enriched = lines.mapIndexed { idx, line ->
            if (idx == 0) line.copy(translationId = "Suaramu") else line.copy(translationId = "Halo & Tetaplah")
        }
        val lrc = ThreeLayerLyricFormatter.formatLrc(
            metadata = LyricMetadata("Voice", "Artist", "YouTube"),
            lines = enriched,
            romanizer = { RomanizerEngine.romanizeIfNonLatin(it) }
        )

        assertTrue(lrc.contains("[00:05.20] 너의 목소리"))
        assertTrue(lrc.contains("[00:05.20] neoui moksori"))
        assertTrue(lrc.contains("[00:05.20] Suaramu"))
        assertTrue(lrc.contains("[00:12.40] Hello & Stay"))
        assertTrue(lrc.contains("[00:12.40] Halo & Tetaplah"))
    }

    @Test
    fun fetchesCaptionsFromInvidiousApiAndDirectSubtitleUrl() {
        val fetcher = YoutubeSubtitleFetcher { url ->
            when (url) {
                "https://inv.example/api/v1/captions/dQw4w9WgXcQ" -> HttpTextResponse(
                    200,
                    """{"captions":[{"label":"English","languageCode":"en","url":"/api/v1/captions/dQw4w9WgXcQ?label=en"}]}"""
                )
                "https://inv.example/api/v1/captions/dQw4w9WgXcQ?label=en" -> HttpTextResponse(
                    200,
                    "WEBVTT\n\n00:01.500 --> 00:04.000\nNever gonna give you up"
                )
                else -> HttpTextResponse(404, "")
            }
        }

        val lines = fetcher.fetchFromInvidious("https://inv.example", "dQw4w9WgXcQ")
        assertEquals(1, lines.size)
        assertEquals(1500L, lines[0].timestampMs)
        assertEquals("Never gonna give you up", lines[0].originalText)
    }
}
