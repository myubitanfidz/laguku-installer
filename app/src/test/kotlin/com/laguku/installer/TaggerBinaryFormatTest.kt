package com.laguku.installer

import com.laguku.installer.lyrics.SyncedLyricLine
import com.laguku.installer.tagger.AudioTagData
import com.laguku.installer.tagger.FlacVorbisTagger
import com.laguku.installer.tagger.Id3v2Tagger
import com.laguku.installer.tagger.Mp4AtomTagger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Base64

class TaggerBinaryFormatTest {

    private val dummyCoverJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x01, 0x02, 0x03)
    private val sampleLyrics = "[00:14.20] 너의 목소리가 들려\n[00:14.20] Neoui moksoriga deullyeo\n[00:14.20] Suaramu terdengar olehku"
    private val sampleTags = AudioTagData(
        title = "Suara Malam",
        artist = "Laguku",
        album = "Debut",
        date = "2026",
        lyrics = sampleLyrics,
        syncedLyrics = listOf(
            SyncedLyricLine(14200L, "너의 목소리가 들려"),
            SyncedLyricLine(14200L, "Neoui moksoriga deullyeo"),
            SyncedLyricLine(14200L, "Suaramu terdengar olehku")
        ),
        coverArtBytes = dummyCoverJpeg,
        coverArtMimeType = "image/jpeg",
        replayGainTrackGain = "-6.42 dB",
        replayGainTrackPeak = "0.912345"
    )

    @Test
    fun flacWritesVorbisCommentPictureAndLastMetadataBlockBit() {
        val streamInfo = ByteArray(34) { 0x11 }
        val flacFixture = ByteArrayOutputStream().apply {
            write("fLaC".toByteArray(StandardCharsets.US_ASCII))
            // STREAMINFO (type 0, isLast = 1 initially, length 34)
            write(0x80)
            write(0x00)
            write(0x00)
            write(34)
            write(streamInfo)
            // Dummy FLAC audio frame
            write(byteArrayOf(0xFF.toByte(), 0xF8.toByte(), 0x69, 0x00))
        }.toByteArray()

        val tagged = FlacVorbisTagger.writeFlacTags(flacFixture, sampleTags)
        assertEquals("fLaC", String(tagged, 0, 4, StandardCharsets.US_ASCII))

        // Traverse metadata blocks and ensure only the last has bit 0x80 set
        var offset = 4
        var lastCount = 0
        var sawVorbis = false
        var sawPicture = false
        while (offset < tagged.size) {
            val header0 = tagged[offset].toInt() and 0xFF
            val isLast = (header0 and 0x80) != 0
            val blockType = header0 and 0x7F
            val len = ((tagged[offset + 1].toInt() and 0xFF) shl 16) or
                ((tagged[offset + 2].toInt() and 0xFF) shl 8) or
                (tagged[offset + 3].toInt() and 0xFF)
            val payload = tagged.copyOfRange(offset + 4, offset + 4 + len)

            if (blockType == 4) {
                sawVorbis = true
                val asText = String(payload, StandardCharsets.UTF_8)
                assertTrue(asText.contains("TITLE=Suara Malam"))
                assertTrue(asText.contains("LYRICS=$sampleLyrics"))
                assertTrue(asText.contains("REPLAYGAIN_TRACK_GAIN=-6.42 dB"))
                assertTrue(asText.contains("REPLAYGAIN_TRACK_PEAK=0.912345"))
            } else if (blockType == 6) {
                sawPicture = true
                val picType = readBeInt(payload, 0)
                assertEquals(3, picType)
                val dataLenOffset = payload.size - 4 - dummyCoverJpeg.size
                assertEquals(dummyCoverJpeg.size, readBeInt(payload, dataLenOffset))
                assertArrayEquals(dummyCoverJpeg, payload.copyOfRange(payload.size - dummyCoverJpeg.size, payload.size))
            }

            offset += 4 + len
            if (isLast) {
                lastCount++
                break
            }
        }

        assertEquals(1, lastCount)
        assertTrue(sawVorbis)
        assertTrue(sawPicture)
        // Verify trailing audio frame survived intact
        assertArrayEquals(
            byteArrayOf(0xFF.toByte(), 0xF8.toByte(), 0x69, 0x00),
            tagged.copyOfRange(offset, tagged.size)
        )
    }

    @Test
    fun opusRewritesOpusTagsWithBase64PictureAndValidOggCrc() {
        val opusHead = "OpusHead".toByteArray(StandardCharsets.US_ASCII) + ByteArray(11)
        val oldTags = "OpusTags".toByteArray(StandardCharsets.US_ASCII) + byteArrayOf(1, 0, 0, 0, 'x'.code.toByte(), 0, 0, 0, 0)
        val audioPacket = byteArrayOf(0x48, 0x01, 0x02, 0x03)

        val oggFixture = ByteArrayOutputStream().apply {
            write(buildOggPage(opusHead, 0x02, 0L, 1234, 0))
            write(buildOggPage(oldTags, 0x00, 0L, 1234, 1))
            write(buildOggPage(audioPacket, 0x04, 960L, 1234, 2))
        }.toByteArray()

        val tagged = FlacVorbisTagger.writeOpusTags(oggFixture, sampleTags)
        val pages = parseOggPageOffsets(tagged)
        assertEquals(3, pages.size)

        // Verify CRC on every page
        for (page in pages) {
            val copy = page.copyOf()
            val storedCrc = readLeInt(copy, 22)
            copy[22] = 0; copy[23] = 0; copy[24] = 0; copy[25] = 0
            assertEquals(FlacVorbisTagger.computeOggCrc32(copy), storedCrc)
        }

        // Verify OpusTags packet content on page 1
        val segCount = pages[1][26].toInt() and 0xFF
        val tagBody = pages[1].copyOfRange(27 + segCount, pages[1].size)
        val tagStr = String(tagBody, StandardCharsets.UTF_8)
        assertTrue(tagStr.startsWith("OpusTags"))
        assertTrue(tagStr.contains("LYRICS=$sampleLyrics"))
        assertTrue(tagStr.contains("REPLAYGAIN_TRACK_GAIN=-6.42 dB"))
        val expectedB64 = Base64.getEncoder().encodeToString(
            FlacVorbisTagger.buildPictureBlockPayload(dummyCoverJpeg, "image/jpeg")
        )
        assertTrue(tagStr.contains("METADATA_BLOCK_PICTURE=$expectedB64"))
    }

    @Test
    fun mp3WritesId3v24WithSynchsafeLengthsUtf8FramesCoverAndSylt() {
        val rawMp3Frame = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00)
        val tagged = Id3v2Tagger.writeMp3Tags(rawMp3Frame, sampleTags)

        assertEquals("ID3", String(tagged, 0, 3, StandardCharsets.US_ASCII))
        assertEquals(0x04, tagged[3].toInt() and 0xFF)
        val tagSize = Id3v2Tagger.decodeSynchsafe(tagged, 6)
        assertEquals(rawMp3Frame.size, tagged.size - (10 + tagSize))
        assertArrayEquals(rawMp3Frame, tagged.copyOfRange(10 + tagSize, tagged.size))

        val tagString = String(tagged, 10, tagSize, StandardCharsets.UTF_8)
        assertTrue(tagString.contains("TIT2"))
        assertTrue(tagString.contains("TPE1"))
        assertTrue(tagString.contains("TXXX"))
        assertTrue(tagString.contains("REPLAYGAIN_TRACK_GAIN"))
        assertTrue(tagString.contains("-6.42 dB"))
        assertTrue(tagString.contains("USLT"))
        assertTrue(tagString.contains("SYLT"))
        assertTrue(tagString.contains("APIC"))
        assertTrue(tagString.contains("Suaramu terdengar olehku"))

        // Verify cover bytes appear verbatim inside APIC
        assertTrue(containsSubarray(tagged, dummyCoverJpeg))
    }

    @Test
    fun wavAppendsEvenPaddedId3ChunkAndUpdatesRiffSize() {
        val wavFixture = ByteArrayOutputStream().apply {
            write("RIFF".toByteArray(StandardCharsets.US_ASCII))
            writeLeInt(36)
            write("WAVE".toByteArray(StandardCharsets.US_ASCII))
            write("fmt ".toByteArray(StandardCharsets.US_ASCII))
            writeLeInt(16)
            write(ByteArray(16))
            write("data".toByteArray(StandardCharsets.US_ASCII))
            writeLeInt(4)
            write(byteArrayOf(1, 2, 3, 4))
        }.toByteArray()

        // Title length chosen to test odd ID3 payload padding safely
        val oddTags = sampleTags.copy(title = "A")
        val tagged = Id3v2Tagger.writeWavTags(wavFixture, oddTags)

        assertEquals("RIFF", String(tagged, 0, 4, StandardCharsets.US_ASCII))
        assertEquals("WAVE", String(tagged, 8, 4, StandardCharsets.US_ASCII))
        assertEquals(tagged.size - 8, readLeInt(tagged, 4))
        assertEquals(0, tagged.size % 2)

        val id3ChunkPos = indexOfAscii(tagged, "id3 ")
        assertTrue(id3ChunkPos >= 44)
        val id3ChunkLen = readLeInt(tagged, id3ChunkPos + 4)
        assertEquals("ID3", String(tagged, id3ChunkPos + 8, 3, StandardCharsets.US_ASCII))
        assertTrue(String(tagged, id3ChunkPos, tagged.size - id3ChunkPos, StandardCharsets.UTF_8).contains("REPLAYGAIN_TRACK_GAIN"))
        assertTrue(containsSubarray(tagged, dummyCoverJpeg))
        val expectedEnd = id3ChunkPos + 8 + id3ChunkLen + (id3ChunkLen and 1)
        assertEquals(tagged.size, expectedEnd)
    }

    @Test
    fun mp4WritesMetaIlstAndAdjustsParentSizesAndStcoOffsets() {
        val mdatPayload = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte())
        val ftyp = wrapMp4Box("ftyp", "M4A ".toByteArray(StandardCharsets.US_ASCII) + ByteArray(4))

        // Build minimal moov with stco pointing to mdat payload
        // Size calculations: ftyp(16) + moov(placeholder) + mdat header(8)
        val stcoPlaceholder = ByteArray(12).apply {
            // version/flags = 0, count = 1, offset = placeholder
            this[7] = 1
        }
        val stcoBox = wrapMp4Box("stco", stcoPlaceholder)
        val stblBox = wrapMp4Box("stbl", stcoBox)
        val minfBox = wrapMp4Box("minf", stblBox)
        val mdiaBox = wrapMp4Box("mdia", minfBox)
        val trakBox = wrapMp4Box("trak", mdiaBox)
        val moovBox = wrapMp4Box("moov", trakBox)

        val initialMdatDataOffset = ftyp.size + moovBox.size + 8
        // Patch initial stco offset inside moovBox
        val stcoOffsetPos = moovBox.size - 4
        writeBeInt(moovBox, stcoOffsetPos, initialMdatDataOffset)

        val mdatBox = wrapMp4Box("mdat", mdatPayload)
        val mp4Fixture = ftyp + moovBox + mdatBox

        val tagged = Mp4AtomTagger.writeMp4Tags(mp4Fixture, sampleTags)

        val newMoovSize = readBeInt(tagged, ftyp.size)
        val newMdatOffset = ftyp.size + newMoovSize
        assertEquals("moov", String(tagged, ftyp.size + 4, 4, StandardCharsets.ISO_8859_1))
        assertEquals("mdat", String(tagged, newMdatOffset + 4, 4, StandardCharsets.ISO_8859_1))

        // Locate stco inside tagged moov and confirm offset now points exactly to mdat payload
        val stcoIdx = indexOfAscii(tagged, "stco")
        assertTrue(stcoIdx in ftyp.size until newMdatOffset)
        val shiftedOffset = readBeInt(tagged, stcoIdx + 12)
        assertEquals(newMdatOffset + 8, shiftedOffset)
        assertArrayEquals(mdatPayload, tagged.copyOfRange(shiftedOffset, shiftedOffset + mdatPayload.size))

        // Verify metadata atoms & cover bytes exist inside ilst
        assertTrue(indexOfAscii(tagged, "ilst") in ftyp.size until newMdatOffset)
        assertTrue(indexOfAscii(tagged, "covr") in ftyp.size until newMdatOffset)
        assertTrue(indexOfAscii(tagged, "----") in ftyp.size until newMdatOffset)
        val moovUtf8 = String(tagged, ftyp.size, newMoovSize, StandardCharsets.UTF_8)
        assertTrue(moovUtf8.contains(sampleLyrics))
        assertTrue(moovUtf8.contains("com.apple.iTunes"))
        assertTrue(moovUtf8.contains("REPLAYGAIN_TRACK_GAIN"))
        assertTrue(moovUtf8.contains("-6.42 dB"))
        assertTrue(containsSubarray(tagged, dummyCoverJpeg))
    }

    private fun wrapMp4Box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(8 + payload.size)
        writeBeInt(out, 8 + payload.size)
        out.write(type.toByteArray(StandardCharsets.ISO_8859_1))
        out.write(payload)
        return out.toByteArray()
    }

    private fun buildOggPage(
        packet: ByteArray,
        headerType: Int,
        granule: Long,
        serial: Int,
        sequence: Int
    ): ByteArray {
        val page = ByteArray(28 + packet.size)
        System.arraycopy("OggS".toByteArray(StandardCharsets.US_ASCII), 0, page, 0, 4)
        page[4] = 0
        page[5] = headerType.toByte()
        for (i in 0 until 8) page[6 + i] = ((granule ushr (i * 8)) and 0xFFL).toByte()
        writeLeInt(page, 14, serial)
        writeLeInt(page, 18, sequence)
        page[26] = 1
        page[27] = packet.size.toByte()
        System.arraycopy(packet, 0, page, 28, packet.size)
        val crc = FlacVorbisTagger.computeOggCrc32(page)
        writeLeInt(page, 22, crc)
        return page
    }

    private fun parseOggPageOffsets(bytes: ByteArray): List<ByteArray> {
        val list = ArrayList<ByteArray>()
        var offset = 0
        while (offset < bytes.size) {
            val segs = bytes[offset + 26].toInt() and 0xFF
            var bodyLen = 0
            for (i in 0 until segs) bodyLen += bytes[offset + 27 + i].toInt() and 0xFF
            val end = offset + 27 + segs + bodyLen
            list.add(bytes.copyOfRange(offset, end))
            offset = end
        }
        return list
    }

    private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    private fun indexOfAscii(haystack: ByteArray, ascii: String): Int {
        val needle = ascii.toByteArray(StandardCharsets.ISO_8859_1)
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun readBeInt(src: ByteArray, offset: Int): Int {
        return ((src[offset].toInt() and 0xFF) shl 24) or
            ((src[offset + 1].toInt() and 0xFF) shl 16) or
            ((src[offset + 2].toInt() and 0xFF) shl 8) or
            (src[offset + 3].toInt() and 0xFF)
    }

    private fun readLeInt(src: ByteArray, offset: Int): Int {
        return (src[offset].toInt() and 0xFF) or
            ((src[offset + 1].toInt() and 0xFF) shl 8) or
            ((src[offset + 2].toInt() and 0xFF) shl 16) or
            ((src[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun writeBeInt(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeBeInt(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = ((value ushr 24) and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 3] = (value and 0xFF).toByte()
    }

    private fun ByteArrayOutputStream.writeLeInt(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
        write((value ushr 16) and 0xFF)
        write((value ushr 24) and 0xFF)
    }

    private fun writeLeInt(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        dst[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
