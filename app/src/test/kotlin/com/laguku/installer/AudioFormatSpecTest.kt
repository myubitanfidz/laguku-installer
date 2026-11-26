package com.laguku.installer

import com.laguku.installer.model.AudioFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioFormatSpecTest {

    @Test
    fun supportsAllFiveFormatsWithExpectedExtensionsMimeAndProfiles() {
        assertEquals(5, AudioFormat.entries.size)

        assertEquals("flac", AudioFormat.FLAC.extension)
        assertEquals("audio/flac", AudioFormat.FLAC.mimeType)
        assertTrue(AudioFormat.FLAC.bitrateProfile.contains("Lossless", ignoreCase = true))

        assertEquals("mp3", AudioFormat.MP3.extension)
        assertEquals("audio/mpeg", AudioFormat.MP3.mimeType)
        assertTrue(AudioFormat.MP3.bitrateProfile.contains("320"))

        assertEquals("m4a", AudioFormat.M4A.extension)
        assertEquals("audio/mp4", AudioFormat.M4A.mimeType)
        assertTrue(AudioFormat.M4A.bitrateProfile.contains("AAC-LC"))

        assertEquals("opus", AudioFormat.OPUS.extension)
        assertEquals("audio/opus", AudioFormat.OPUS.mimeType)
        assertTrue(AudioFormat.OPUS.bitrateProfile.contains("160"))

        assertEquals("wav", AudioFormat.WAV.extension)
        assertEquals("audio/wav", AudioFormat.WAV.mimeType)
        assertTrue(AudioFormat.WAV.bitrateProfile.contains("PCM"))
    }

    @Test
    fun resolvesFormatFromExtensionCaseInsensitively() {
        assertEquals(AudioFormat.FLAC, AudioFormat.fromExtension(".FLAC"))
        assertEquals(AudioFormat.MP3, AudioFormat.fromExtension("mp3"))
        assertEquals(AudioFormat.M4A, AudioFormat.fromExtension("M4A"))
        assertEquals(AudioFormat.OPUS, AudioFormat.fromExtension(".opus"))
        assertNotNull(AudioFormat.fromExtension("wav"))
        assertNull(AudioFormat.fromExtension("ogg"))
    }
}
