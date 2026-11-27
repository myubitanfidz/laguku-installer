package com.laguku.installer.tagger

import com.laguku.installer.lyrics.SyncedLyricLine
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Pure-binary ID3v2.4 (UTF-8, 28-bit synchsafe sizes) writer for `.mp3`
 * and RIFF `"id3 "` chunk writer (with 2-byte even padding) for `.wav`.
 */
object Id3v2Tagger {

    private const val ENCODING_UTF8 = 0x03
    private const val PICTURE_TYPE_FRONT_COVER = 0x03
    private const val SYLT_TIMESTAMP_MS = 0x02
    private const val SYLT_CONTENT_LYRICS = 0x01
    private val ID3_MAGIC = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte())
    private val RIFF_MAGIC = "RIFF".toByteArray(StandardCharsets.US_ASCII)
    private val WAVE_MAGIC = "WAVE".toByteArray(StandardCharsets.US_ASCII)
    private val ID3_CHUNK_ID = "id3 ".toByteArray(StandardCharsets.US_ASCII)

    fun writeMp3Tags(file: File, tags: AudioTagData) {
        file.writeBytes(writeMp3Tags(file.readBytes(), tags))
    }

    fun writeMp3Tags(input: ByteArray, tags: AudioTagData): ByteArray {
        val audioStart = findExistingId3v2End(input)
        val id3Tag = buildId3v24Tag(tags)
        val out = ByteArrayOutputStream(id3Tag.size + (input.size - audioStart))
        out.write(id3Tag)
        out.write(input, audioStart, input.size - audioStart)
        return out.toByteArray()
    }

    fun writeWavTags(file: File, tags: AudioTagData) {
        file.writeBytes(writeWavTags(file.readBytes(), tags))
    }

    fun writeWavTags(input: ByteArray, tags: AudioTagData): ByteArray {
        require(
            input.size >= 12 &&
                input.sliceArray(0 until 4).contentEquals(RIFF_MAGIC) &&
                input.sliceArray(8 until 12).contentEquals(WAVE_MAGIC)
        ) { "Invalid WAV file: missing RIFF/WAVE header" }

        val out = ByteArrayOutputStream(input.size + 4096)
        out.write(RIFF_MAGIC)
        out.write(ByteArray(4)) // placeholder for RIFF size
        out.write(WAVE_MAGIC)

        var offset = 12
        while (offset + 8 <= input.size) {
            val chunkId = String(input, offset, 4, StandardCharsets.US_ASCII)
            val chunkSize = readLeInt(input, offset + 4)
            require(chunkSize >= 0) { "Negative WAV chunk size at $offset" }
            val dataStart = offset + 8
            val dataEnd = dataStart + chunkSize
            require(dataEnd <= input.size) { "Truncated WAV chunk '$chunkId' at $offset" }

            val paddedSize = chunkSize + (chunkSize and 1)
            val nextOffset = minOf(input.size, dataStart + paddedSize)

            if (!chunkId.equals("id3 ", ignoreCase = true)) {
                out.write(input, offset, 8)
                out.write(input, dataStart, chunkSize)
                if ((chunkSize and 1) != 0) {
                    out.write(0)
                }
            }
            offset = nextOffset
        }

        val id3Tag = buildId3v24Tag(tags)
        out.write(ID3_CHUNK_ID)
        writeLeInt(out, id3Tag.size)
        out.write(id3Tag)
        if ((id3Tag.size and 1) != 0) {
            out.write(0)
        }

        val result = out.toByteArray()
        val riffPayloadSize = result.size - 8
        writeLeInt(result, 4, riffPayloadSize)
        return result
    }

    fun buildId3v24Tag(tags: AudioTagData): ByteArray {
        val frames = ByteArrayOutputStream()
        if (tags.title.isNotEmpty()) frames.write(buildTextFrame("TIT2", tags.title))
        if (tags.artist.isNotEmpty()) frames.write(buildTextFrame("TPE1", tags.artist))
        if (tags.album.isNotEmpty()) frames.write(buildTextFrame("TALB", tags.album))
        if (tags.date.isNotEmpty()) frames.write(buildTextFrame("TDRC", tags.date))
        if (tags.lyrics.isNotEmpty()) frames.write(buildUsltFrame(tags.lyrics))
        if (tags.syncedLyrics.isNotEmpty()) frames.write(buildSyltFrame(tags.syncedLyrics))
        if (tags.replayGainTrackGain.isNotEmpty()) {
            frames.write(buildTxxxFrame("REPLAYGAIN_TRACK_GAIN", tags.replayGainTrackGain))
        }
        if (tags.replayGainTrackPeak.isNotEmpty()) {
            frames.write(buildTxxxFrame("REPLAYGAIN_TRACK_PEAK", tags.replayGainTrackPeak))
        }

        val cover = tags.coverArtBytes
        if (cover != null && cover.isNotEmpty()) {
            frames.write(buildApicFrame(cover, tags.coverArtMimeType))
        }

        val body = frames.toByteArray()
        val out = ByteArrayOutputStream(10 + body.size)
        out.write(ID3_MAGIC)
        out.write(0x04) // ID3v2.4
        out.write(0x00) // revision
        out.write(0x00) // flags
        out.write(encodeSynchsafe(body.size))
        out.write(body)
        return out.toByteArray()
    }

    private fun buildTextFrame(frameId: String, text: String): ByteArray {
        val textBytes = text.toByteArray(StandardCharsets.UTF_8)
        val payload = ByteArrayOutputStream(1 + textBytes.size)
        payload.write(ENCODING_UTF8)
        payload.write(textBytes)
        return wrapFrame(frameId, payload.toByteArray())
    }

    private fun buildTxxxFrame(description: String, value: String): ByteArray {
        val descBytes = description.toByteArray(StandardCharsets.UTF_8)
        val valBytes = value.toByteArray(StandardCharsets.UTF_8)
        val payload = ByteArrayOutputStream(2 + descBytes.size + valBytes.size)
        payload.write(ENCODING_UTF8)
        payload.write(descBytes)
        payload.write(0x00)
        payload.write(valBytes)
        return wrapFrame("TXXX", payload.toByteArray())
    }

    private fun buildUsltFrame(lyrics: String): ByteArray {
        val lyricsBytes = lyrics.toByteArray(StandardCharsets.UTF_8)
        val payload = ByteArrayOutputStream(5 + lyricsBytes.size)
        payload.write(ENCODING_UTF8)
        payload.write("eng".toByteArray(StandardCharsets.US_ASCII))
        payload.write(0x00) // empty descriptor null terminator (UTF-8)
        payload.write(lyricsBytes)
        return wrapFrame("USLT", payload.toByteArray())
    }

    private fun buildSyltFrame(syncedLyrics: List<SyncedLyricLine>): ByteArray {
        val payload = ByteArrayOutputStream()
        payload.write(ENCODING_UTF8)
        payload.write("eng".toByteArray(StandardCharsets.US_ASCII))
        payload.write(SYLT_TIMESTAMP_MS)
        payload.write(SYLT_CONTENT_LYRICS)
        payload.write(0x00) // empty descriptor null terminator

        for (line in syncedLyrics) {
            val lineBytes = line.text.toByteArray(StandardCharsets.UTF_8)
            payload.write(lineBytes)
            payload.write(0x00)
            val ts = line.timestampMs.coerceAtLeast(0L).toInt()
            payload.write((ts ushr 24) and 0xFF)
            payload.write((ts ushr 16) and 0xFF)
            payload.write((ts ushr 8) and 0xFF)
            payload.write(ts and 0xFF)
        }
        return wrapFrame("SYLT", payload.toByteArray())
    }

    private fun buildApicFrame(coverBytes: ByteArray, mimeType: String): ByteArray {
        val mimeBytes = mimeType.toByteArray(StandardCharsets.US_ASCII)
        val payload = ByteArrayOutputStream(4 + mimeBytes.size + coverBytes.size)
        payload.write(ENCODING_UTF8)
        payload.write(mimeBytes)
        payload.write(0x00)
        payload.write(PICTURE_TYPE_FRONT_COVER)
        payload.write(0x00) // empty description null terminator
        payload.write(coverBytes)
        return wrapFrame("APIC", payload.toByteArray())
    }

    private fun wrapFrame(frameId: String, payload: ByteArray): ByteArray {
        val idBytes = frameId.toByteArray(StandardCharsets.US_ASCII)
        require(idBytes.size == 4) { "Invalid ID3 frame ID: $frameId" }
        val out = ByteArrayOutputStream(10 + payload.size)
        out.write(idBytes)
        out.write(encodeSynchsafe(payload.size))
        out.write(0x00)
        out.write(0x00)
        out.write(payload)
        return out.toByteArray()
    }

    private fun findExistingId3v2End(input: ByteArray): Int {
        if (input.size < 10) return 0
        if (input[0] != ID3_MAGIC[0] || input[1] != ID3_MAGIC[1] || input[2] != ID3_MAGIC[2]) {
            return 0
        }
        val flags = input[5].toInt() and 0xFF
        val size = decodeSynchsafe(input, 6)
        val footerSize = if ((flags and 0x10) != 0) 10 else 0
        return (10 + size + footerSize).coerceAtMost(input.size)
    }

    fun encodeSynchsafe(value: Int): ByteArray {
        return byteArrayOf(
            ((value ushr 21) and 0x7F).toByte(),
            ((value ushr 14) and 0x7F).toByte(),
            ((value ushr 7) and 0x7F).toByte(),
            (value and 0x7F).toByte()
        )
    }

    fun decodeSynchsafe(src: ByteArray, offset: Int): Int {
        return ((src[offset].toInt() and 0x7F) shl 21) or
            ((src[offset + 1].toInt() and 0x7F) shl 14) or
            ((src[offset + 2].toInt() and 0x7F) shl 7) or
            (src[offset + 3].toInt() and 0x7F)
    }

    private fun readLeInt(src: ByteArray, offset: Int): Int {
        return (src[offset].toInt() and 0xFF) or
            ((src[offset + 1].toInt() and 0xFF) shl 8) or
            ((src[offset + 2].toInt() and 0xFF) shl 16) or
            ((src[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun writeLeInt(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }

    private fun writeLeInt(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        dst[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
