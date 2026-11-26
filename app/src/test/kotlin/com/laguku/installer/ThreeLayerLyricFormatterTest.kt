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
}
