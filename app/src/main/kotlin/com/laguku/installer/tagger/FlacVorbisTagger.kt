package com.laguku.installer.tagger

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Pure-binary Vorbis Comment and METADATA_BLOCK_PICTURE writer for `.flac` (`fLaC`)
 * and Ogg Opus (`.opus`, `OpusTags`) containers.
 */
object FlacVorbisTagger {

    private const val VENDOR = "Laguku Music Installer"
    private const val FLAC_BLOCK_VORBIS_COMMENT = 4
    private const val FLAC_BLOCK_PICTURE = 6
    private const val PICTURE_TYPE_FRONT_COVER = 3
    private val FLAC_MAGIC = byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte())
    private val OGG_MAGIC = byteArrayOf('O'.code.toByte(), 'g'.code.toByte(), 'g'.code.toByte(), 'S'.code.toByte())
    private val OPUS_TAGS_MAGIC = "OpusTags".toByteArray(StandardCharsets.US_ASCII)

    private val OGG_CRC_TABLE = IntArray(256) { index ->
        var r = index shl 24
        repeat(8) {
            r = if ((r and Int.MIN_VALUE) != 0) (r shl 1) xor 0x04C11DB7 else r shl 1
        }
        r
    }

    fun writeFlacTags(file: File, tags: AudioTagData) {
        val updated = writeFlacTags(file.readBytes(), tags)
        file.writeBytes(updated)
    }

    fun writeFlacTags(input: ByteArray, tags: AudioTagData): ByteArray {
        require(input.size >= 8 && input.sliceArray(0 until 4).contentEquals(FLAC_MAGIC)) {
            "Invalid FLAC stream: missing fLaC header"
        }

        val preservedBlocks = ArrayList<Pair<Int, ByteArray>>()
        var offset = 4
        var reachedLast = false
        while (!reachedLast && offset + 4 <= input.size) {
            val header0 = input[offset].toInt() and 0xFF
            reachedLast = (header0 and 0x80) != 0
            val blockType = header0 and 0x7F
            val length = ((input[offset + 1].toInt() and 0xFF) shl 16) or
                ((input[offset + 2].toInt() and 0xFF) shl 8) or
                (input[offset + 3].toInt() and 0xFF)
            val dataStart = offset + 4
            val dataEnd = dataStart + length
            require(dataEnd <= input.size) { "Truncated FLAC metadata block at offset $offset" }

            if (blockType != FLAC_BLOCK_VORBIS_COMMENT && blockType != FLAC_BLOCK_PICTURE) {
                preservedBlocks.add(blockType to input.copyOfRange(dataStart, dataEnd))
            }
            offset = dataEnd
        }

        val audioFramesOffset = offset
        val newBlocks = ArrayList<Pair<Int, ByteArray>>(preservedBlocks.size + 2)
        newBlocks.addAll(preservedBlocks)
        newBlocks.add(FLAC_BLOCK_VORBIS_COMMENT to buildVorbisCommentPayload(tags, includePictureField = false))

        val cover = tags.coverArtBytes
        if (cover != null && cover.isNotEmpty()) {
            newBlocks.add(FLAC_BLOCK_PICTURE to buildPictureBlockPayload(cover, tags.coverArtMimeType))
        }

        val out = ByteArrayOutputStream(input.size + 1024)
        out.write(FLAC_MAGIC)
        for (i in newBlocks.indices) {
            val (type, payload) = newBlocks[i]
            val isLast = i == newBlocks.lastIndex
            val firstByte = (if (isLast) 0x80 else 0x00) or (type and 0x7F)
            out.write(firstByte)
            out.write((payload.size ushr 16) and 0xFF)
            out.write((payload.size ushr 8) and 0xFF)
            out.write(payload.size and 0xFF)
            out.write(payload)
        }
        out.write(input, audioFramesOffset, input.size - audioFramesOffset)
        return out.toByteArray()
    }

    fun writeOpusTags(file: File, tags: AudioTagData) {
        val updated = writeOpusTags(file.readBytes(), tags)
        file.writeBytes(updated)
    }

    fun writeOpusTags(input: ByteArray, tags: AudioTagData): ByteArray {
        val pages = parseOggPages(input)
        require(pages.size >= 2) { "Invalid Ogg Opus stream: expected at least 2 pages" }

        val bosPage = pages[0]
        val serial = bosPage.serial
        val out = ByteArrayOutputStream(input.size + 2048)
        out.write(bosPage.rawBytes)

        // Collect all packets from page 1..N, keeping packet boundaries accurate.
        val tailPackets = ArrayList<Pair<ByteArray, Long>>()
        val currentPacket = ByteArrayOutputStream()
        var currentGranule = 0L
        var replacedOpusTags = false
        var lastKnownGranule = 0L

        for (pIndex in 1 until pages.size) {
            val page = pages[pIndex]
            currentGranule = page.granulePosition
            var bodyPos = 0
            for (segLen in page.segmentTable) {
                currentPacket.write(page.body, bodyPos, segLen)
                bodyPos += segLen
                if (segLen < 255) {
                    val pkt = currentPacket.toByteArray()
                    currentPacket.reset()
                    if (!replacedOpusTags && isOpusTagsPacket(pkt)) {
                        replacedOpusTags = true
                    } else {
                        tailPackets.add(pkt to currentGranule)
                        lastKnownGranule = currentGranule
                    }
                }
            }
        }
        require(replacedOpusTags) { "OpusTags packet not found in Ogg Opus stream" }
        if (currentPacket.size() > 0) {
            tailPackets.add(currentPacket.toByteArray() to lastKnownGranule)
        }

        var nextSeq = 1
        val opusTagsPacket = buildOpusTagsPacket(tags)
        val tagPages = buildOggPagesForPacket(
            packet = opusTagsPacket,
            serial = serial,
            startSequence = nextSeq,
            granulePosition = 0L,
            isEos = tailPackets.isEmpty()
        )
        for (tp in tagPages) {
            out.write(tp)
            nextSeq++
        }

        for (i in tailPackets.indices) {
            val (pkt, granule) = tailPackets[i]
            val pktPages = buildOggPagesForPacket(
                packet = pkt,
                serial = serial,
                startSequence = nextSeq,
                granulePosition = granule,
                isEos = (i == tailPackets.lastIndex)
            )
            for (pp in pktPages) {
                out.write(pp)
                nextSeq++
            }
        }
        return out.toByteArray()
    }

    private fun buildOpusTagsPacket(tags: AudioTagData): ByteArray {
        val comments = buildVorbisCommentPayload(tags, includePictureField = true)
        val out = ByteArrayOutputStream(OPUS_TAGS_MAGIC.size + comments.size)
        out.write(OPUS_TAGS_MAGIC)
        out.write(comments)
        return out.toByteArray()
    }

    internal fun buildVorbisCommentPayload(tags: AudioTagData, includePictureField: Boolean): ByteArray {
        val entries = ArrayList<String>()
        if (tags.title.isNotBlank()) entries.add("TITLE=${tags.title}")
        if (tags.artist.isNotBlank()) entries.add("ARTIST=${tags.artist}")
        if (tags.album.isNotBlank()) entries.add("ALBUM=${tags.album}")
        if (tags.date.isNotBlank()) entries.add("DATE=${tags.date}")
        if (tags.lyrics.isNotBlank()) entries.add("LYRICS=${tags.lyrics}")
        if (tags.replayGainTrackGain.isNotBlank()) {
            entries.add("REPLAYGAIN_TRACK_GAIN=${tags.replayGainTrackGain}")
        }
        if (tags.replayGainTrackPeak.isNotBlank()) {
            entries.add("REPLAYGAIN_TRACK_PEAK=${tags.replayGainTrackPeak}")
        }

        val cover = tags.coverArtBytes
        if (includePictureField && cover != null && cover.isNotEmpty()) {
            val picBlock = buildPictureBlockPayload(cover, tags.coverArtMimeType)
            val b64 = Base64.getEncoder().encodeToString(picBlock)
            entries.add("METADATA_BLOCK_PICTURE=$b64")
        }

        val vendorBytes = VENDOR.toByteArray(StandardCharsets.UTF_8)
        val out = ByteArrayOutputStream()
        writeLeInt(out, vendorBytes.size)
        out.write(vendorBytes)
        writeLeInt(out, entries.size)
        for (entry in entries) {
            val b = entry.toByteArray(StandardCharsets.UTF_8)
            writeLeInt(out, b.size)
            out.write(b)
        }
        return out.toByteArray()
    }

    internal fun buildPictureBlockPayload(coverBytes: ByteArray, mimeType: String): ByteArray {
        val mimeBytes = mimeType.toByteArray(StandardCharsets.UTF_8)
        val descBytes = "Cover".toByteArray(StandardCharsets.UTF_8)
        val out = ByteArrayOutputStream(32 + mimeBytes.size + descBytes.size + coverBytes.size)
        writeBeInt(out, PICTURE_TYPE_FRONT_COVER)
        writeBeInt(out, mimeBytes.size)
        out.write(mimeBytes)
        writeBeInt(out, descBytes.size)
        out.write(descBytes)
        writeBeInt(out, 0) // width
        writeBeInt(out, 0) // height
        writeBeInt(out, 0) // color depth
        writeBeInt(out, 0) // indexed colors
        writeBeInt(out, coverBytes.size)
        out.write(coverBytes)
        return out.toByteArray()
    }

    private fun isOpusTagsPacket(packet: ByteArray): Boolean {
        if (packet.size < OPUS_TAGS_MAGIC.size) return false
        for (i in OPUS_TAGS_MAGIC.indices) {
            if (packet[i] != OPUS_TAGS_MAGIC[i]) return false
        }
        return true
    }

    private data class OggPage(
        val rawBytes: ByteArray,
        val headerType: Int,
        val granulePosition: Long,
        val serial: Int,
        val sequence: Int,
        val segmentTable: IntArray,
        val body: ByteArray
    )

    private fun parseOggPages(input: ByteArray): List<OggPage> {
        val pages = ArrayList<OggPage>()
        var offset = 0
        while (offset < input.size) {
            require(offset + 27 <= input.size) { "Truncated Ogg page header at $offset" }
            require(
                input[offset] == OGG_MAGIC[0] &&
                    input[offset + 1] == OGG_MAGIC[1] &&
                    input[offset + 2] == OGG_MAGIC[2] &&
                    input[offset + 3] == OGG_MAGIC[3]
            ) { "Invalid OggS capture pattern at $offset" }

            val headerType = input[offset + 5].toInt() and 0xFF
            val granule = readLeLong(input, offset + 6)
            val serial = readLeInt(input, offset + 14)
            val sequence = readLeInt(input, offset + 18)
            val pageSegments = input[offset + 26].toInt() and 0xFF
            val segTableStart = offset + 27
            val bodyStart = segTableStart + pageSegments
            require(bodyStart <= input.size) { "Truncated Ogg segment table at $offset" }

            val segTable = IntArray(pageSegments)
            var bodySize = 0
            for (i in 0 until pageSegments) {
                val len = input[segTableStart + i].toInt() and 0xFF
                segTable[i] = len
                bodySize += len
            }
            val pageEnd = bodyStart + bodySize
            require(pageEnd <= input.size) { "Truncated Ogg page body at $offset" }

            pages.add(
                OggPage(
                    rawBytes = input.copyOfRange(offset, pageEnd),
                    headerType = headerType,
                    granulePosition = granule,
                    serial = serial,
                    sequence = sequence,
                    segmentTable = segTable,
                    body = input.copyOfRange(bodyStart, pageEnd)
                )
            )
            offset = pageEnd
        }
        return pages
    }

    private fun buildOggPagesForPacket(
        packet: ByteArray,
        serial: Int,
        startSequence: Int,
        granulePosition: Long,
        isEos: Boolean
    ): List<ByteArray> {
        val segments = ArrayList<Int>()
        var remaining = packet.size
        while (remaining >= 255) {
            segments.add(255)
            remaining -= 255
        }
        segments.add(remaining)

        val pages = ArrayList<ByteArray>()
        var segIdx = 0
        var bodyOffset = 0
        var seq = startSequence

        while (segIdx < segments.size) {
            val segCount = minOf(255, segments.size - segIdx)
            val isFirstPageOfPacket = segIdx == 0
            val isLastPageOfPacket = (segIdx + segCount) == segments.size

            var chunkLen = 0
            for (i in 0 until segCount) {
                chunkLen += segments[segIdx + i]
            }

            var headerType = 0x00
            if (!isFirstPageOfPacket) headerType = headerType or 0x01
            if (isEos && isLastPageOfPacket) headerType = headerType or 0x04

            val pageGranule = if (isLastPageOfPacket) granulePosition else -1L
            val pageBytes = ByteArray(27 + segCount + chunkLen)
            System.arraycopy(OGG_MAGIC, 0, pageBytes, 0, 4)
            pageBytes[4] = 0 // version
            pageBytes[5] = headerType.toByte()
            writeLeLong(pageBytes, 6, pageGranule)
            writeLeInt(pageBytes, 14, serial)
            writeLeInt(pageBytes, 18, seq)
            // CRC bytes 22..25 stay 0 before checksum calculation
            pageBytes[26] = segCount.toByte()
            for (i in 0 until segCount) {
                pageBytes[27 + i] = segments[segIdx + i].toByte()
            }
            System.arraycopy(packet, bodyOffset, pageBytes, 27 + segCount, chunkLen)

            val crc = computeOggCrc32(pageBytes)
            writeLeInt(pageBytes, 22, crc)

            pages.add(pageBytes)
            segIdx += segCount
            bodyOffset += chunkLen
            seq++
        }
        return pages
    }

    internal fun computeOggCrc32(page: ByteArray): Int {
        var crc = 0
        for (b in page) {
            val tableIdx = ((crc ushr 24) xor (b.toInt() and 0xFF)) and 0xFF
            crc = (crc shl 8) xor OGG_CRC_TABLE[tableIdx]
        }
        return crc
    }

    private fun writeLeInt(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }

    private fun writeBeInt(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeLeInt(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        dst[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun writeLeLong(dst: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            dst[offset + i] = ((value ushr (i * 8)) and 0xFFL).toByte()
        }
    }

    private fun readLeInt(src: ByteArray, offset: Int): Int {
        return (src[offset].toInt() and 0xFF) or
            ((src[offset + 1].toInt() and 0xFF) shl 8) or
            ((src[offset + 2].toInt() and 0xFF) shl 16) or
            ((src[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun readLeLong(src: ByteArray, offset: Int): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = v or ((src[offset + i].toLong() and 0xFFL) shl (i * 8))
        }
        return v
    }
}
