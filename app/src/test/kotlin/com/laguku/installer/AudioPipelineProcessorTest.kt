package com.laguku.installer

import com.laguku.installer.installer.AudioPipelineProcessor
import com.laguku.installer.installer.PcmAudioData
import com.laguku.installer.model.AudioFormat
import com.laguku.installer.tagger.AudioTagData
import com.laguku.installer.tagger.FlacVorbisTagger
import com.laguku.installer.tagger.Id3v2Tagger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.sin

class AudioPipelineProcessorTest {

    private fun createSineWavePcm(
        sampleRate: Int = 44_100,
        channels: Int = 2,
        durationMs: Int = 120
    ): PcmAudioData {
        val totalSamples = (sampleRate * durationMs) / 1000
        val pcm = ByteArray(totalSamples * channels * 2)
        for (i in 0 until totalSamples) {
            val value = (sin(2.0 * PI * 440.0 * i / sampleRate) * 16000.0).toInt().toShort()
            for (ch in 0 until channels) {
                val idx = (i * channels + ch) * 2
                pcm[idx] = (value.toInt() and 0xFF).toByte()
                pcm[idx + 1] = ((value.toInt() ushr 8) and 0xFF).toByte()
            }
        }
        return PcmAudioData(pcm, sampleRate, channels)
    }

    @Test
    fun encodesRealPlayableWavFlacAndMp3ThenAcceptsBinaryTaggers() {
        val tempDir = Files.createTempDirectory("laguku_pipeline_test").toFile()
        try {
            val pcm = createSineWavePcm()
            val tags = AudioTagData(
                title = "Nada 440Hz",
                artist = "Laguku Lab",
                album = "Test Suite",
                lyrics = "[00:00.00] Tes gelombang asli"
            )

            // 1. WAV encoding + ID3 chunk tagging
            val wavFile = File(tempDir, "tone.wav")
            AudioPipelineProcessor.encodePcmToWav(pcm, wavFile)
            assertEquals(AudioFormat.WAV, AudioPipelineProcessor.detectContainerFormat(wavFile))
            assertTrue(wavFile.length() > pcm.pcm16Le.size)
            Id3v2Tagger.writeWavTags(wavFile, tags)
            val wavBytes = wavFile.readBytes()
            assertEquals("RIFF", String(wavBytes, 0, 4, StandardCharsets.US_ASCII))
            assertTrue(String(wavBytes, StandardCharsets.UTF_8).contains("Tes gelombang asli"))

            // 2. FLAC encoding (real STREAMINFO + RFC 9639 FIXED linear predictor + Rice coding) + Vorbis tagging
            val flacFile = File(tempDir, "tone.flac")
            AudioPipelineProcessor.encodePcmToFlac(pcm, flacFile)
            assertEquals(AudioFormat.FLAC, AudioPipelineProcessor.detectContainerFormat(flacFile))
            assertTrue(
                "Compressed FLAC (${flacFile.length()}) should be >= 35% smaller than raw PCM (${pcm.pcm16Le.size})",
                flacFile.length() < (pcm.pcm16Le.size * 0.65).toLong()
            )
            val rawFlac = flacFile.readBytes()
            assertEquals(0xFF, rawFlac[42].toInt() and 0xFF)
            assertEquals(0xF8, rawFlac[43].toInt() and 0xFF)
            val replayGain = AudioPipelineProcessor.calculateReplayGain(pcm)
            assertTrue(replayGain.trackGainDb.endsWith(" dB"))
            val peakVal = replayGain.trackPeak.toDouble()
            assertTrue(peakVal in 0.45..0.55)
            FlacVorbisTagger.writeFlacTags(
                flacFile,
                tags.copy(
                    replayGainTrackGain = replayGain.trackGainDb,
                    replayGainTrackPeak = replayGain.trackPeak
                )
            )
            val taggedFlac = flacFile.readBytes()
            assertEquals(AudioFormat.FLAC, AudioPipelineProcessor.detectContainerFormat(flacFile))
            val flacText = String(taggedFlac, StandardCharsets.UTF_8)
            assertTrue(flacText.contains("TITLE=Nada 440Hz"))
            assertTrue(flacText.contains("REPLAYGAIN_TRACK_GAIN=${replayGain.trackGainDb}"))

            // 3. MP3 encoding via pure-Java LAME + ID3v2.4 tagging
            val mp3File = File(tempDir, "tone.mp3")
            AudioPipelineProcessor.encodePcmToMp3(pcm, mp3File, bitrateKbps = 320)
            assertEquals(AudioFormat.MP3, AudioPipelineProcessor.detectContainerFormat(mp3File))
            assertTrue(mp3File.length() > 1000L)
            Id3v2Tagger.writeMp3Tags(mp3File, tags)
            val taggedMp3 = mp3File.readBytes()
            assertEquals("ID3", String(taggedMp3, 0, 3, StandardCharsets.US_ASCII))
            assertTrue(String(taggedMp3, StandardCharsets.UTF_8).contains("Tes gelombang asli"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun resamplesPcmTo48kHzAndDetectsAllFiveContainerHeaders() {
        val src = createSineWavePcm(sampleRate = 44_100, channels = 2, durationMs = 100)
        val resampled = AudioPipelineProcessor.resamplePcm16(src, 48_000)
        assertEquals(48_000, resampled.sampleRate)
        assertEquals(2, resampled.channelCount)
        val expectedFrames = (4410L * 48_000L / 44_100L).toInt()
        assertEquals(expectedFrames * 4, resampled.pcm16Le.size)

        assertEquals(
            AudioFormat.M4A,
            AudioPipelineProcessor.detectContainerFormat(
                byteArrayOf(0, 0, 0, 16, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
            )
        )
        assertEquals(
            AudioFormat.OPUS,
            AudioPipelineProcessor.detectContainerFormat(
                ("OggS" + "\u0000".repeat(24) + "OpusHead").toByteArray(StandardCharsets.ISO_8859_1)
            )
        )
    }

    @Test
    fun buildsValidRfc7845OpusHeadCsdHeader() {
        val stereoHead = AudioPipelineProcessor.buildOpusHeadCsd(channelCount = 2, sampleRate = 48_000)
        assertEquals(19, stereoHead.size)
        assertEquals("OpusHead", String(stereoHead, 0, 8, StandardCharsets.US_ASCII))
        assertEquals(1, stereoHead[8].toInt() and 0xFF) // version
        assertEquals(2, stereoHead[9].toInt() and 0xFF) // stereo channels
        val preSkip = (stereoHead[10].toInt() and 0xFF) or ((stereoHead[11].toInt() and 0xFF) shl 8)
        assertEquals(312, preSkip)
        val sampleRate = (stereoHead[12].toInt() and 0xFF) or
            ((stereoHead[13].toInt() and 0xFF) shl 8) or
            ((stereoHead[14].toInt() and 0xFF) shl 16) or
            ((stereoHead[15].toInt() and 0xFF) shl 24)
        assertEquals(48_000, sampleRate)
        assertEquals(0, stereoHead[18].toInt() and 0xFF) // mapping family 0

        val monoHead = AudioPipelineProcessor.buildOpusHeadCsd(channelCount = 1, sampleRate = 48_000)
        assertEquals(19, monoHead.size)
        assertEquals(1, monoHead[9].toInt() and 0xFF)
    }
}
