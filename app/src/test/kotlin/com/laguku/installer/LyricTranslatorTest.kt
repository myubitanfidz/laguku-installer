package com.laguku.installer

import com.laguku.installer.lyrics.HttpTextResponse
import com.laguku.installer.lyrics.LyricLineInput
import com.laguku.installer.lyrics.LyricMetadata
import com.laguku.installer.lyrics.LyricTranslator
import com.laguku.installer.lyrics.ThreeLayerLyricFormatter
import com.laguku.installer.lyrics.WordToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricTranslatorTest {

    @Test
    fun translatesSingleLineAndBatchesIntoThreeLayerFormatter() {
        val translator = LyricTranslator { url ->
            when {
                url.contains("sl=auto") && url.contains("%0A") -> HttpTextResponse(
                    200,
                    """[[["Suaramu terdengar olehku\n","너의 목소리가 들려",null,null,1],["Malam ini terasa sunyi","오늘 밤은 고요해",null,null,1]],null,"ko"]"""
                )
                else -> HttpTextResponse(
                    200,
                    """[[["Aku merindukanmu","I miss you",null,null,1]],null,"en"]"""
                )
            }
        }

        assertEquals("Aku merindukanmu", translator.translateLineToIndonesian("I miss you"))

        val inputs = listOf(
            LyricLineInput(
                timestampMs = 14200L,
                originalText = "너의 목소리가 들려",
                wordTokens = listOf(WordToken(14200L, "너의")),
                romanization = "Neoui moksoriga deullyeo"
            ),
            LyricLineInput(
                timestampMs = 18500L,
                originalText = "오늘 밤은 고요해",
                romanization = "Oneul bameun goyohae"
            )
        )

        val translated = translator.translateLinesToIndonesian(inputs)
        assertEquals("Suaramu terdengar olehku", translated[0].translationId)
        assertEquals(1, translated[0].wordTokens.size)
        assertEquals("Neoui moksoriga deullyeo", translated[0].romanization)
        assertEquals("Malam ini terasa sunyi", translated[1].translationId)

        val lrc = ThreeLayerLyricFormatter.formatLrc(
            LyricMetadata("Voice", "Laguku", "Album"),
            translated
        )
        assertTrue(lrc.contains("[00:14.20] Suaramu terdengar olehku"))
        assertTrue(lrc.contains("[00:18.50] Malam ini terasa sunyi"))
    }

    @Test
    fun returnsNullSafelyWhenAlreadyIndonesianOrOfflineOrMalformed() {
        val sameTextTranslator = LyricTranslator {
            HttpTextResponse(200, """[[["Cinta ini selamanya","Cinta ini selamanya"]]]""")
        }
        assertNull(sameTextTranslator.translateLineToIndonesian("Cinta ini selamanya"))

        val offlineTranslator = LyricTranslator {
            throw java.net.UnknownHostException("offline")
        }
        val original = listOf(LyricLineInput(5000L, "Hello world"))
        val unchanged = offlineTranslator.translateLinesToIndonesian(original)
        assertNull(unchanged[0].translationId)

        val httpErrorTranslator = LyricTranslator { HttpTextResponse(503, "Service Unavailable") }
        assertNull(httpErrorTranslator.translateLineToIndonesian("Hello"))

        val badJsonTranslator = LyricTranslator { HttpTextResponse(200, "{broken json") }
        assertNull(badJsonTranslator.translateLineToIndonesian("Hello"))
    }
}
