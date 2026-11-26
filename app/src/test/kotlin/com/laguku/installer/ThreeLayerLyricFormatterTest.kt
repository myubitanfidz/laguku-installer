package com.laguku.installer

import com.laguku.installer.lyrics.LyricLineInput
import com.laguku.installer.lyrics.LyricMetadata
import com.laguku.installer.lyrics.SyncedLyricLine
import com.laguku.installer.lyrics.ThreeLayerLyricFormatter
import com.laguku.installer.lyrics.WordToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreeLayerLyricFormatterTest {

    @Test
    fun formatsNonLatinThreeLayerWithWordTokensAndHeaders() {
        val metadata = LyricMetadata(
            title = "Voice",
            artist = "Laguku Artist",
            album = "Midnight"
        )
        val lines = listOf(
            LyricLineInput(
                timestampMs = 14200L,
                originalText = "너의 목소리가 들려",
                wordTokens = listOf(
                    WordToken(14200L, "너의"),
                    WordToken(14850L, "목소리가"),
                    WordToken(15600L, "들려")
                ),
                romanization = "Neoui moksoriga deullyeo",
                translationId = "Suaramu terdengar olehku"
            )
        )

        val lrc = ThreeLayerLyricFormatter.formatLrc(metadata, lines)
        val expected = """
            [ti:Voice]
            [ar:Laguku Artist]
            [al:Midnight]
            [by:Laguku Music Installer]

            [00:14.20] <00:14.20> 너의 <00:14.85> 목소리가 <00:15.60> 들려
            [00:14.20] Neoui moksoriga deullyeo
            [00:14.20] Suaramu terdengar olehku
        """.trimIndent()

        assertEquals(expected, lrc)
    }

    @Test
    fun omitsRomanizationAutomaticallyForLatinLyrics() {
        val metadata = LyricMetadata(
            title = "Stay",
            artist = "Singer",
            album = "Single"
        )
        val lines = listOf(
            LyricLineInput(
                timestampMs = 5000L,
                originalText = "Hold on to the night",
                romanization = "Should Be Ignored",
                translationId = "Bertahanlah hingga malam"
            )
        )

        val lrc = ThreeLayerLyricFormatter.formatLrc(metadata, lines) { "AutoIgnored" }
        assertTrue(lrc.contains("[00:05.00] Hold on to the night"))
        assertTrue(lrc.contains("[00:05.00] Bertahanlah hingga malam"))
        assertFalse(lrc.contains("Should Be Ignored"))
        assertFalse(lrc.contains("AutoIgnored"))
    }

    @Test
    fun detectsNonLatinScriptsAndMapsSyncedLyricLinesForSylt() {
        assertTrue(ThreeLayerLyricFormatter.containsNonLatinScript("こんにちは"))
        assertTrue(ThreeLayerLyricFormatter.containsNonLatinScript("カタカナ"))
        assertTrue(ThreeLayerLyricFormatter.containsNonLatinScript("你好世界"))
        assertTrue(ThreeLayerLyricFormatter.containsNonLatinScript("Привет"))
        assertTrue(ThreeLayerLyricFormatter.containsNonLatinScript("مرحبا"))
        assertFalse(ThreeLayerLyricFormatter.containsNonLatinScript("Hello World 123!"))

        val lines = listOf(
            LyricLineInput(
                timestampMs = 20500L,
                originalText = "さくら",
                translationId = "Bunga sakura"
            ),
            LyricLineInput(
                timestampMs = 10000L,
                originalText = "First Latin line",
                translationId = "Baris Latin pertama"
            )
        )

        val synced = ThreeLayerLyricFormatter.toSyncedLyricLines(lines) { source ->
            if (source == "さくら") "sakura" else "ignored"
        }

        assertEquals(
            listOf(
                SyncedLyricLine(10000L, "First Latin line"),
                SyncedLyricLine(10000L, "Baris Latin pertama"),
                SyncedLyricLine(20500L, "さくら"),
                SyncedLyricLine(20500L, "sakura"),
                SyncedLyricLine(20500L, "Bunga sakura")
            ),
            synced
        )
    }

    @Test
    fun interpolatesProportionalWordTimestampsAndFormatsValidTtml() {
        val metadata = LyricMetadata(
            title = "Voice & Echo",
            artist = "Laguku",
            album = "Night"
        )
        val lines = listOf(
            LyricLineInput(
                timestampMs = 10_000L,
                originalText = "너의 목소리",
                romanization = "neoui moksori",
                translationId = "Suaramu"
            ),
            LyricLineInput(
                timestampMs = 15_000L,
                originalText = "Stay here",
                translationId = "Tetap di sini"
            )
        )

        val lrcWithWords = ThreeLayerLyricFormatter.formatLrc(
            metadata = metadata,
            lines = lines,
            interpolateWordTimestamps = true
        )
        // "너의" (2 chars) starts at 00:10.00, "목소리" (3 chars) starts at 10000 + (2/5)*5000 = 00:12.00
        assertTrue(lrcWithWords.contains("[00:10.00] <00:10.00> 너의 <00:12.00> 목소리"))

        val ttml = ThreeLayerLyricFormatter.formatToTtml(metadata, lines)
        assertTrue(ttml.startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"))
        assertTrue(ttml.contains("<tt xmlns=\"http://www.w3.org/ns/ttml\""))
        assertTrue(ttml.contains("<ttm:title>Voice &amp; Echo</ttm:title>"))
        assertTrue(ttml.contains("<p begin=\"00:00:10.000\" end=\"00:00:15.000\" ttm:agent=\"v1\">"))
        assertTrue(ttml.contains("<span begin=\"00:00:10.000\" end=\"00:00:12.000\">너의</span>"))
        assertTrue(ttml.contains("<span begin=\"00:00:12.000\" end=\"00:00:15.000\">목소리</span>"))
        assertTrue(ttml.contains("<span ttm:role=\"x-roman\">neoui moksori</span>"))
        assertTrue(ttml.contains("<span ttm:role=\"x-translation\" xml:lang=\"id\">Suaramu</span>"))
        assertTrue(ttml.contains("<p begin=\"00:00:15.000\" end=\"00:00:19.000\" ttm:agent=\"v1\">"))
        assertFalse(ttml.contains("Stay here</span>\n        <span ttm:role=\"x-roman\">"))
        assertTrue(ttml.contains("</tt>"))
    }
}
