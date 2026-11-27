package com.laguku.installer.tagger

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Pure-binary MP4/M4A iTunes metadata writer targeting `moov -> udta -> meta -> ilst`
 * and adjusting parent atom sizes plus `stco`/`co64` chunk offsets.
 */
object Mp4AtomTagger {

    private const val TYPE_UTF8 = 1
    private const val TYPE_JPEG = 13
    private const val TYPE_PNG = 14
    private val CONTAINER_BOXES = setOf("moov", "trak", "mdia", "minf", "stbl")

    fun writeMp4Tags(file: File, tags: AudioTagData) {
        file.writeBytes(writeMp4Tags(file.readBytes(), tags))
    }

    fun writeMp4Tags(input: ByteArray, tags: AudioTagData): ByteArray {
        val topBoxes = parseBoxes(input, 0, input.size)
        val moovBox = topBoxes.firstOrNull { it.type == "moov" }
            ?: throw IllegalArgumentException("Invalid MP4/M4A: missing 'moov' atom")

        val oldMoovStart = moovBox.offset
        val oldMoovEnd = moovBox.offset + moovBox.size
        val oldMoovSize = moovBox.size

        val moovChildren = parseBoxes(input, moovBox.payloadOffset, oldMoovEnd)
        val newMoovPayload = ByteArrayOutputStream()

        var existingUdtaOtherChildren = ByteArray(0)
        for (child in moovChildren) {
            if (child.type != "udta") {
                newMoovPayload.write(input, child.offset, child.size)
            } else {
                val udtaChildren = parseBoxes(input, child.payloadOffset, child.offset + child.size)
                val otherUdta = ByteArrayOutputStream()
                for (uChild in udtaChildren) {
                    if (uChild.type != "meta") {
                        otherUdta.write(input, uChild.offset, uChild.size)
                    }
                }
                existingUdtaOtherChildren = otherUdta.toByteArray()
            }
        }

        val metaAtom = buildMetaAtom(tags)
        val udtaPayload = ByteArrayOutputStream(existingUdtaOtherChildren.size + metaAtom.size)
        udtaPayload.write(existingUdtaOtherChildren)
        udtaPayload.write(metaAtom)
        newMoovPayload.write(wrapBox("udta", udtaPayload.toByteArray()))

        val newMoov = wrapBox("moov", newMoovPayload.toByteArray())
        val delta = newMoov.size - oldMoovSize
        if (delta != 0) {
            shiftChunkOffsetsInBox(newMoov, 0, newMoov.size, oldMoovEnd, delta)
        }

        val out = ByteArrayOutputStream(input.size + delta)
        out.write(input, 0, oldMoovStart)
        out.write(newMoov)
        out.write(input, oldMoovEnd, input.size - oldMoovEnd)
        return out.toByteArray()
    }

    private fun buildMetaAtom(tags: AudioTagData): ByteArray {
        // hdlr FullBox (33 bytes)
        val hdlrPayload = ByteArrayOutputStream(25)
        writeBeInt(hdlrPayload, 0) // version + flags
        writeBeInt(hdlrPayload, 0) // pre_defined
        hdlrPayload.write("mdir".toByteArray(StandardCharsets.US_ASCII))
        hdlrPayload.write("appl".toByteArray(StandardCharsets.US_ASCII))
        hdlrPayload.write(ByteArray(8)) // reserved
        hdlrPayload.write(0x00) // empty name
        val hdlrBox = wrapBox("hdlr", hdlrPayload.toByteArray())

        val ilstPayload = ByteArrayOutputStream()
        if (tags.title.isNotEmpty()) ilstPayload.write(buildTextIlstItem("\u00A9nam", tags.title))
        if (tags.artist.isNotEmpty()) ilstPayload.write(buildTextIlstItem("\u00A9ART", tags.artist))
        if (tags.album.isNotEmpty()) ilstPayload.write(buildTextIlstItem("\u00A9alb", tags.album))
        if (tags.date.isNotEmpty()) ilstPayload.write(buildTextIlstItem("\u00A9day", tags.date))
        if (tags.lyrics.isNotEmpty()) ilstPayload.write(buildTextIlstItem("\u00A9lyr", tags.lyrics))
        if (tags.replayGainTrackGain.isNotEmpty()) {
            ilstPayload.write(buildFreeformAtom("com.apple.iTunes", "REPLAYGAIN_TRACK_GAIN", tags.replayGainTrackGain))
        }
        if (tags.replayGainTrackPeak.isNotEmpty()) {
            ilstPayload.write(buildFreeformAtom("com.apple.iTunes", "REPLAYGAIN_TRACK_PEAK", tags.replayGainTrackPeak))
        }

        val cover = tags.coverArtBytes
        if (cover != null && cover.isNotEmpty()) {
            val imageType = detectImageDataType(cover, tags.coverArtMimeType)
            ilstPayload.write(buildDataIlstItem("covr", imageType, cover))
        }

        val ilstBox = wrapBox("ilst", ilstPayload.toByteArray())

        val metaPayload = ByteArrayOutputStream(4 + hdlrBox.size + ilstBox.size)
        writeBeInt(metaPayload, 0) // meta FullBox version + flags
        metaPayload.write(hdlrBox)
        metaPayload.write(ilstBox)
        return wrapBox("meta", metaPayload.toByteArray())
    }

    private fun detectImageDataType(coverBytes: ByteArray, mimeType: String): Int {
        val isPngMagic = coverBytes.size >= 4 &&
            coverBytes[0] == 0x89.toByte() &&
            coverBytes[1] == 'P'.code.toByte() &&
            coverBytes[2] == 'N'.code.toByte() &&
            coverBytes[3] == 'G'.code.toByte()
        return if (isPngMagic || mimeType.contains("png", ignoreCase = true)) TYPE_PNG else TYPE_JPEG
    }

    private fun buildTextIlstItem(atomName: String, text: String): ByteArray {
        return buildDataIlstItem(atomName, TYPE_UTF8, text.toByteArray(StandardCharsets.UTF_8))
    }

    private fun buildFreeformAtom(mean: String, name: String, value: String): ByteArray {
        val meanPayload = ByteArrayOutputStream()
        writeBeInt(meanPayload, 0) // FullBox version + flags
        meanPayload.write(mean.toByteArray(StandardCharsets.UTF_8))
        val meanBox = wrapBox("mean", meanPayload.toByteArray())

        val namePayload = ByteArrayOutputStream()
        writeBeInt(namePayload, 0)
        namePayload.write(name.toByteArray(StandardCharsets.UTF_8))
        val nameBox = wrapBox("name", namePayload.toByteArray())

        val valBytes = value.toByteArray(StandardCharsets.UTF_8)
        val dataPayload = ByteArrayOutputStream(8 + valBytes.size)
        writeBeInt(dataPayload, TYPE_UTF8)
        writeBeInt(dataPayload, 0)
        dataPayload.write(valBytes)
        val dataBox = wrapBox("data", dataPayload.toByteArray())

        val combined = ByteArrayOutputStream(meanBox.size + nameBox.size + dataBox.size)
        combined.write(meanBox)
        combined.write(nameBox)
        combined.write(dataBox)
        return wrapBox("----", combined.toByteArray())
    }

    private fun buildDataIlstItem(atomName: String, dataType: Int, valueBytes: ByteArray): ByteArray {
        val dataPayload = ByteArrayOutputStream(8 + valueBytes.size)
        writeBeInt(dataPayload, dataType)
        writeBeInt(dataPayload, 0) // locale
        dataPayload.write(valueBytes)
        val dataBox = wrapBox("data", dataPayload.toByteArray())
        return wrapBox(atomName, dataBox)
    }

    private fun wrapBox(type: String, payload: ByteArray): ByteArray {
        val typeBytes = type.toByteArray(StandardCharsets.ISO_8859_1)
        require(typeBytes.size == 4) { "MP4 atom type must be 4 bytes: $type" }
        val size = 8 + payload.size
        val out = ByteArrayOutputStream(size)
        writeBeInt(out, size)
        out.write(typeBytes)
        out.write(payload)
        return out.toByteArray()
    }

    private fun shiftChunkOffsetsInBox(
        bytes: ByteArray,
        start: Int,
        end: Int,
        thresholdOffset: Int,
        delta: Int
    ) {
        var pos = start
        while (pos + 8 <= end) {
            val size = readBeInt(bytes, pos)
            if (size < 8 || pos + size > end) break
            val type = String(bytes, pos + 4, 4, StandardCharsets.ISO_8859_1)
            val payloadStart = pos + 8
            val boxEnd = pos + size

            when {
                type == "stco" && payloadStart + 8 <= boxEnd -> {
                    val count = readBeInt(bytes, payloadStart + 4)
                    var entryPos = payloadStart + 8
                    for (i in 0 until count) {
                        if (entryPos + 4 > boxEnd) break
                        val oldChunkOffset = readBeInt(bytes, entryPos)
                        if (oldChunkOffset >= thresholdOffset) {
                            writeBeInt(bytes, entryPos, oldChunkOffset + delta)
                        }
                        entryPos += 4
                    }
                }
                type == "co64" && payloadStart + 8 <= boxEnd -> {
                    val count = readBeInt(bytes, payloadStart + 4)
                    var entryPos = payloadStart + 8
                    for (i in 0 until count) {
                        if (entryPos + 8 > boxEnd) break
                        val oldChunkOffset = readBeLong(bytes, entryPos)
                        if (oldChunkOffset >= thresholdOffset.toLong()) {
                            writeBeLong(bytes, entryPos, oldChunkOffset + delta.toLong())
                        }
                        entryPos += 8
                    }
                }
                type in CONTAINER_BOXES -> {
                    shiftChunkOffsetsInBox(bytes, payloadStart, boxEnd, thresholdOffset, delta)
                }
            }
            pos = boxEnd
        }
    }

    private data class Mp4Box(
        val type: String,
        val offset: Int,
        val size: Int,
        val payloadOffset: Int
    )

    private fun parseBoxes(bytes: ByteArray, start: Int, end: Int): List<Mp4Box> {
        val boxes = ArrayList<Mp4Box>()
        var pos = start
        while (pos + 8 <= end) {
            val rawSize = readBeInt(bytes, pos).toLong() and 0xFFFFFFFFL
            val type = String(bytes, pos + 4, 4, StandardCharsets.ISO_8859_1)
            val boxSize: Int
            val payloadOffset: Int
            when (rawSize) {
                0L -> {
                    boxSize = end - pos
                    payloadOffset = pos + 8
                }
                1L -> {
                    require(pos + 16 <= end) { "Truncated 64-bit MP4 box at $pos" }
                    boxSize = readBeLong(bytes, pos + 8).toInt()
                    payloadOffset = pos + 16
                }
                else -> {
                    boxSize = rawSize.toInt()
                    payloadOffset = pos + 8
                }
            }
            require(boxSize >= 8 && pos + boxSize <= end) { "Invalid MP4 box '$type' size=$boxSize at $pos" }
            boxes.add(Mp4Box(type, pos, boxSize, payloadOffset))
            pos += boxSize
        }
        return boxes
    }

    private fun readBeInt(src: ByteArray, offset: Int): Int {
        return ((src[offset].toInt() and 0xFF) shl 24) or
            ((src[offset + 1].toInt() and 0xFF) shl 16) or
            ((src[offset + 2].toInt() and 0xFF) shl 8) or
            (src[offset + 3].toInt() and 0xFF)
    }

    private fun readBeLong(src: ByteArray, offset: Int): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = (v shl 8) or (src[offset + i].toLong() and 0xFFL)
        }
        return v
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

    private fun writeBeLong(dst: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            dst[offset + i] = ((value ushr ((7 - i) * 8)) and 0xFFL).toByte()
        }
    }
}
