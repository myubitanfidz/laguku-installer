package com.laguku.installer

import com.laguku.installer.lyrics.RomanizerEngine
import com.laguku.installer.lyrics.RomanizerEngine.ScriptType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RomanizerEngineTest {

    @Test
    fun detectsScriptsAccuratelyAndSkipsLatin() {
        assertEquals(ScriptType.LATIN, RomanizerEngine.detectScript("Keep holding on 123"))
        assertEquals(ScriptType.HANGUL, RomanizerEngine.detectScript("너의 목소리가 들려"))
        assertEquals(ScriptType.JAPANESE, RomanizerEngine.detectScript("さくら しゃしん カタカナ"))
        assertEquals(ScriptType.CJK, RomanizerEngine.detectScript("你好世界"))
        assertEquals(ScriptType.CYRILLIC, RomanizerEngine.detectScript("Привет мир"))
        assertEquals(ScriptType.ARABIC, RomanizerEngine.detectScript("مرحبا"))

        assertNull(RomanizerEngine.romanizeIfNonLatin("Already Latin text!"))
    }

    @Test
    fun transliteratesHangulKanaCyrillicArabicAndCjk() {
        val hangul = RomanizerEngine.romanizeIfNonLatin("사랑")
        assertEquals("sarang", hangul)

        val japanese = RomanizerEngine.romanizeIfNonLatin("さくら しゃしん きっと")
        assertEquals("sakura shashin kitto", japanese)

        val cyrillic = RomanizerEngine.romanizeIfNonLatin("Привет")
        assertEquals("Privet", cyrillic)

        val arabic = RomanizerEngine.romanizeIfNonLatin("سلام")
        assertNotNull(arabic)
        assertTrue(arabic!!.contains("slam"))

        val cjk = RomanizerEngine.romanizeIfNonLatin("你好世界")
        assertEquals("ni hao shi jie", cjk)
    }
}
