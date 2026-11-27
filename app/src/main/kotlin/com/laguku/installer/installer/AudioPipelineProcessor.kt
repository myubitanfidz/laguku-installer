package com.laguku.installer.installer

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import com.laguku.installer.model.AudioFormat
import de.sciss.jump3r.mp3.BitStream
import de.sciss.jump3r.mp3.GainAnalysis
import de.sciss.jump3r.mp3.ID3Tag
import de.sciss.jump3r.mp3.Lame
import de.sciss.jump3r.mp3.MPEGMode
import de.sciss.jump3r.mp3.Parse
import de.sciss.jump3r.mp3.Presets
import de.sciss.jump3r.mp3.Quantize
import de.sciss.jump3r.mp3.QuantizePVT
import de.sciss.jump3r.mp3.Reservoir
import de.sciss.jump3r.mp3.Takehiro
import de.sciss.jump3r.mp3.VBRTag
import de.sciss.jump3r.mp3.VbrMode
import de.sciss.jump3r.mp3.Version
import de.sciss.jump3r.mpg.Common
import de.sciss.jump3r.mpg.Interface
import de.sciss.jump3r.mpg.MPGLib
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

data class ReplayGainInfo(
    val trackGainDb: String,
    val trackPeak: String
)

data class ProcessedAudioResult(
    val file: File,
    val replayGain: ReplayGainInfo?
)

data class PcmAudioData(
    val pcm16Le: ByteArray,
    val sampleRate: Int,
    val channelCount: Int
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PcmAudioData) return false
        return sampleRate == other.sampleRate &&
            channelCount == other.channelCount &&
            pcm16Le.contentEquals(other.pcm16Le)
    }

    override fun hashCode(): Int {
        var result = pcm16Le.contentHashCode()
        result = 31 * result + sampleRate
        result = 31 * result + channelCount
        return result
    }
}

/**
 * Real audio downloader and multi-format transcoder using Android native
 * `MediaExtractor`/`MediaCodec`/`MediaMuxer`, pure-Java LAME (`jump3r`) for MP3,
 * and pure-Kotlin lossless FLAC/WAV encoders.
 */
object AudioPipelineProcessor {

    private val FLAC_CRC8_TABLE = IntArray(256) { i ->
        var crc = i
        repeat(8) {
            crc = if ((crc and 0x80) != 0) ((crc shl 1) xor 0x07) and 0xFF else (crc shl 1) and 0xFF
        }
        crc
    }

    private val FLAC_CRC16_TABLE = IntArray(256) { i ->
        var crc = i shl 8
        repeat(8) {
            crc = if ((crc and 0x8000) != 0) ((crc shl 1) xor 0x8005) and 0xFFFF else (crc shl 1) and 0xFFFF
        }
        crc
    }

    fun processAudio(
        sourceUrl: String,
        targetFormat: AudioFormat,
        workDir: File,
        taskId: String,
        onProgress: (Int) -> Unit
    ): File = processAudioWithAnalysis(sourceUrl, targetFormat, workDir, taskId, onProgress).file

    fun processAudioWithAnalysis(
        sourceUrl: String,
        targetFormat: AudioFormat,
        workDir: File,
        taskId: String,
        onProgress: (Int) -> Unit
    ): ProcessedAudioResult {
        val rawDownload = File(workDir, "laguku_tmp_${taskId}_src.bin")
        val targetFile = File(workDir, "laguku_tmp_${taskId}.${targetFormat.extension}")

        try {
            downloadAudioStream(sourceUrl, rawDownload) { pct ->
                onProgress((pct * 55) / 100)
            }

            val detected = detectContainerFormat(rawDownload)
            if (detected == targetFormat) {
                val gain = runCatching { calculateReplayGain(decodeToPcm16(rawDownload)) }.getOrNull()
                if (!rawDownload.renameTo(targetFile)) {
                    rawDownload.copyTo(targetFile, overwrite = true)
                }
                onProgress(100)
                return ProcessedAudioResult(targetFile, gain)
            }

            onProgress(60)
            val pcm = decodeToPcm16(rawDownload)
            val gain = calculateReplayGain(pcm)
            onProgress(80)

            when (targetFormat) {
                AudioFormat.WAV -> encodePcmToWav(pcm, targetFile)
                AudioFormat.FLAC -> encodePcmToFlac(pcm, targetFile)
                AudioFormat.MP3 -> encodePcmToMp3(pcm, targetFile, bitrateKbps = 320)
                AudioFormat.M4A -> encodePcmToM4a(pcm, targetFile)
                AudioFormat.OPUS -> encodePcmToOpus(pcm, targetFile)
            }
            onProgress(100)
            return ProcessedAudioResult(targetFile, gain)
        } finally {
            runCatching {
                if (rawDownload.exists()) rawDownload.delete()
            }
        }
    }

    /**
     * Computes `REPLAYGAIN_TRACK_GAIN` (referenced to -18.0 dBFS RMS target) and `REPLAYGAIN_TRACK_PEAK`
     * from 16-bit signed PCM samples.
     */
    fun calculateReplayGain(pcm: PcmAudioData): ReplayGainInfo {
        val totalSamples = pcm.pcm16Le.size / 2
        if (totalSamples <= 0) {
            return ReplayGainInfo("+0.00 dB", "0.000000")
        }

        var sumSquares = 0.0
        var maxAbs = 0
        for (i in 0 until totalSamples) {
            val sample = readLeShort(pcm.pcm16Le, i * 2).toInt()
            val absSample = if (sample < 0) -sample else sample
            if (absSample > maxAbs) maxAbs = absSample
            val norm = sample.toDouble() / 32768.0
            sumSquares += norm * norm
        }

        val rms = sqrt(sumSquares / totalSamples.toDouble()).coerceAtLeast(1e-9)
        val rmsDbfs = 20.0 * log10(rms)
        val gainDb = (-18.0 - rmsDbfs).coerceIn(-24.0, 12.0)
        val peak = (maxAbs.toDouble() / 32768.0).coerceIn(0.0, 1.0)

        return ReplayGainInfo(
            trackGainDb = String.format(Locale.US, "%+.2f dB", gainDb),
            trackPeak = String.format(Locale.US, "%.6f", peak)
        )
    }

    fun downloadAudioStream(
        sourceUrl: String,
        destFile: File,
        onProgress: (Int) -> Unit
    ) {
        val conn = (URL(sourceUrl).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "LagukuMusicInstaller/1.0 (Android)")
        }
        try {
            val status = conn.responseCode
            if (status !in 200..299) {
                throw IOException("Gagal mengunduh aliran audio (HTTP $status)")
            }
            val totalBytes = conn.contentLengthLong
            conn.inputStream.use { input ->
                FileOutputStream(destFile).use { out ->
                    val buffer = ByteArray(16 * 1024)
                    var copied = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        copied += read
                        if (totalBytes > 0L) {
                            onProgress(((copied * 100L) / totalBytes).toInt().coerceIn(0, 100))
                        }
                    }
                }
            }
            if (!destFile.exists() || destFile.length() == 0L) {
                throw IOException("Aliran audio yang diunduh kosong")
            }
            onProgress(100)
        } finally {
            conn.disconnect()
        }
    }

    fun detectContainerFormat(file: File): AudioFormat? {
        if (!file.exists() || file.length() < 4L) return null
        val header = ByteArray(minOf(128L, file.length()).toInt())
        file.inputStream().use { it.read(header) }
        return detectContainerFormat(header)
    }

    fun detectContainerFormat(header: ByteArray): AudioFormat? {
        if (header.size < 4) return null
        val magic4 = String(header, 0, 4, StandardCharsets.ISO_8859_1)
        if (magic4 == "fLaC") return AudioFormat.FLAC
        if (magic4 == "OggS") {
            val text = String(header, StandardCharsets.ISO_8859_1)
            if (text.contains("OpusHead")) return AudioFormat.OPUS
        }
        if (header.size >= 12 && magic4 == "RIFF" &&
            String(header, 8, 4, StandardCharsets.ISO_8859_1) == "WAVE"
        ) {
            return AudioFormat.WAV
        }
        if (header.size >= 8 && String(header, 4, 4, StandardCharsets.ISO_8859_1) == "ftyp") {
            return AudioFormat.M4A
        }
        if (magic4.startsWith("ID3")) return AudioFormat.MP3
        val b0 = header[0].toInt() and 0xFF
        val b1 = header[1].toInt() and 0xFF
        if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) return AudioFormat.MP3
        return null
    }

    fun decodeToPcm16(inputFile: File): PcmAudioData {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(inputFile.absolutePath)
            var audioTrackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    trackFormat = fmt
                    break
                }
            }
            require(audioTrackIndex >= 0 && trackFormat != null) {
                "Berkas sumber tidak memiliki trek audio yang valid"
            }

            extractor.selectTrack(audioTrackIndex)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME)!!
            var sampleRate = trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channelCount = trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmEncoding = 2 // AudioFormat.ENCODING_PCM_16BIT

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(trackFormat, null, null, 0)
            codec.start()

            val pcmOut = ByteArrayOutputStream()
            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val newFmt = codec.outputFormat
                        if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                        if (newFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = newFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val chunk = ByteArray(bufferInfo.size)
                            outBuf.get(chunk)
                            if (pcmEncoding == 4) { // ENCODING_PCM_FLOAT -> 16-bit LE
                                appendFloatPcmAsPcm16(chunk, pcmOut)
                            } else {
                                pcmOut.write(chunk)
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            val pcmBytes = pcmOut.toByteArray()
            require(pcmBytes.isNotEmpty()) { "Hasil dekoding PCM kosong" }
            return PcmAudioData(pcmBytes, sampleRate, channelCount)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun appendFloatPcmAsPcm16(floatBytes: ByteArray, out: ByteArrayOutputStream) {
        val bb = ByteBuffer.wrap(floatBytes).order(ByteOrder.LITTLE_ENDIAN)
        while (bb.remaining() >= 4) {
            val sample = bb.float.coerceIn(-1f, 1f)
            val s16 = (sample * 32767f).toInt().toShort()
            out.write(s16.toInt() and 0xFF)
            out.write((s16.toInt() ushr 8) and 0xFF)
        }
    }

    fun resamplePcm16(pcm: PcmAudioData, targetSampleRate: Int): PcmAudioData {
        if (pcm.sampleRate == targetSampleRate || pcm.pcm16Le.isEmpty()) return pcm
        val bytesPerFrame = pcm.channelCount * 2
        val inFrames = pcm.pcm16Le.size / bytesPerFrame
        if (inFrames <= 1) return pcm

        val outFrames = ((inFrames.toLong() * targetSampleRate.toLong()) / pcm.sampleRate.toLong())
            .toInt()
            .coerceAtLeast(1)
        val out = ByteArray(outFrames * bytesPerFrame)
        val ratio = (inFrames - 1).toDouble() / (outFrames - 1).coerceAtLeast(1).toDouble()

        for (outFrame in 0 until outFrames) {
            val srcPos = outFrame * ratio
            val idx0 = srcPos.toInt().coerceIn(0, inFrames - 1)
            val idx1 = (idx0 + 1).coerceIn(0, inFrames - 1)
            val frac = srcPos - idx0

            for (ch in 0 until pcm.channelCount) {
                val s0 = readLeShort(pcm.pcm16Le, (idx0 * pcm.channelCount + ch) * 2).toDouble()
                val s1 = readLeShort(pcm.pcm16Le, (idx1 * pcm.channelCount + ch) * 2).toDouble()
                val interpolated = (s0 + (s1 - s0) * frac).toInt().coerceIn(-32768, 32767)
                val dstOffset = (outFrame * pcm.channelCount + ch) * 2
                out[dstOffset] = (interpolated and 0xFF).toByte()
                out[dstOffset + 1] = ((interpolated ushr 8) and 0xFF).toByte()
            }
        }
        return PcmAudioData(out, targetSampleRate, pcm.channelCount)
    }

    fun encodePcmToWav(pcm: PcmAudioData, outFile: File) {
        val dataSize = pcm.pcm16Le.size
        val byteRate = pcm.sampleRate * pcm.channelCount * 2
        val blockAlign = pcm.channelCount * 2
        val riffSize = 36 + dataSize + (dataSize and 1)

        BufferedOutputStream(FileOutputStream(outFile)).use { out ->
            out.write("RIFF".toByteArray(StandardCharsets.US_ASCII))
            writeLeInt(out, riffSize)
            out.write("WAVE".toByteArray(StandardCharsets.US_ASCII))
            out.write("fmt ".toByteArray(StandardCharsets.US_ASCII))
            writeLeInt(out, 16)
            writeLeShort(out, 1) // PCM
            writeLeShort(out, pcm.channelCount)
            writeLeInt(out, pcm.sampleRate)
            writeLeInt(out, byteRate)
            writeLeShort(out, blockAlign)
            writeLeShort(out, 16)
            out.write("data".toByteArray(StandardCharsets.US_ASCII))
            writeLeInt(out, dataSize)
            out.write(pcm.pcm16Le)
            if ((dataSize and 1) != 0) out.write(0)
        }
    }

    /**
     * Pure-Kotlin RFC 9639 lossless FLAC encoder using FIXED linear predictor
     * (orders 0..4) with optimal 4-bit Rice residual coding (falling back to verbatim
     * only when a block is incompressible), valid `STREAMINFO`, and frame CRC-8 + CRC-16.
     */
    fun encodePcmToFlac(pcm: PcmAudioData, outFile: File) {
        val channels = pcm.channelCount.coerceIn(1, 8)
        val bytesPerFrame = channels * 2
        val totalSamples = (pcm.pcm16Le.size / bytesPerFrame).toLong()
        val md5 = MessageDigest.getInstance("MD5").digest(pcm.pcm16Le)
        val blockSizeMax = 4096

        BufferedOutputStream(FileOutputStream(outFile)).use { out ->
            out.write("fLaC".toByteArray(StandardCharsets.US_ASCII))
            // STREAMINFO metadata block (type 0, isLast = true, length = 34)
            out.write(0x80)
            out.write(0x00)
            out.write(0x00)
            out.write(34)

            val streamInfo = ByteArray(34)
            streamInfo[0] = (blockSizeMax ushr 8).toByte()
            streamInfo[1] = (blockSizeMax and 0xFF).toByte()
            streamInfo[2] = (blockSizeMax ushr 8).toByte()
            streamInfo[3] = (blockSizeMax and 0xFF).toByte()

            val packedHigh = (pcm.sampleRate.toLong() shl 12) or
                (((channels - 1).toLong() and 0x7L) shl 9) or
                (15L shl 4) or
                ((totalSamples ushr 32) and 0xFL)
            val packedLow = totalSamples and 0xFFFFFFFFL
            for (i in 0 until 4) {
                streamInfo[10 + i] = ((packedHigh ushr ((3 - i) * 8)) and 0xFFL).toByte()
            }
            for (i in 0 until 4) {
                streamInfo[14 + i] = ((packedLow ushr ((3 - i) * 8)) and 0xFFL).toByte()
            }
            System.arraycopy(md5, 0, streamInfo, 18, 16)
            out.write(streamInfo)

            var sampleOffset = 0
            var frameNumber = 0
            val srCode = flacSampleRateCode(pcm.sampleRate)
            val frameBuf = ByteArrayOutputStream(blockSizeMax * bytesPerFrame + 32)
            val channelSamples = IntArray(blockSizeMax)
            val residuals = IntArray(blockSizeMax)
            val candidateResiduals = IntArray(blockSizeMax)
            val bitWriter = FlacBitWriter(blockSizeMax * bytesPerFrame + 64)

            while (sampleOffset < totalSamples.toInt()) {
                val blockSize = minOf(blockSizeMax, totalSamples.toInt() - sampleOffset)
                frameBuf.reset()

                val bsCode = if (blockSize == 4096) 0x0C else 0x07
                frameBuf.write(0xFF)
                frameBuf.write(0xF8) // sync + fixed block size strategy (0)
                frameBuf.write((bsCode shl 4) or srCode)
                frameBuf.write((((channels - 1) and 0x0F) shl 4) or (0x04 shl 1))
                writeFlacUtf8Number(frameBuf, frameNumber.toLong())

                if (bsCode == 0x07) {
                    val v = blockSize - 1
                    frameBuf.write((v ushr 8) and 0xFF)
                    frameBuf.write(v and 0xFF)
                }
                if (srCode == 0x0E) {
                    val rate10 = pcm.sampleRate / 10
                    frameBuf.write((rate10 ushr 8) and 0xFF)
                    frameBuf.write(rate10 and 0xFF)
                }

                val headerBytes = frameBuf.toByteArray()
                frameBuf.write(computeFlacCrc8(headerBytes))

                bitWriter.reset()
                bitWriter.writeBytes(frameBuf.toByteArray())

                for (ch in 0 until channels) {
                    for (s in 0 until blockSize) {
                        val byteIdx = ((sampleOffset + s) * channels + ch) * 2
                        channelSamples[s] = readLeShort(pcm.pcm16Le, byteIdx).toInt()
                    }
                    encodeFlacChannelSubframe(
                        samples = channelSamples,
                        blockSize = blockSize,
                        residuals = residuals,
                        scratch = candidateResiduals,
                        bitWriter = bitWriter
                    )
                }

                bitWriter.alignToByte()
                val frameWithoutCrc = bitWriter.toByteArray()
                val crc16 = computeFlacCrc16(frameWithoutCrc)
                out.write(frameWithoutCrc)
                out.write((crc16 ushr 8) and 0xFF)
                out.write(crc16 and 0xFF)

                sampleOffset += blockSize
                frameNumber++
            }
        }
    }

    private fun encodeFlacChannelSubframe(
        samples: IntArray,
        blockSize: Int,
        residuals: IntArray,
        scratch: IntArray,
        bitWriter: FlacBitWriter
    ) {
        val maxOrder = minOf(4, blockSize - 1)
        var bestOrder = 0
        var bestAbsSum = Long.MAX_VALUE

        for (order in 0..maxOrder) {
            var absSum = 0L
            for (i in order until blockSize) {
                val r = when (order) {
                    0 -> samples[i]
                    1 -> samples[i] - samples[i - 1]
                    2 -> samples[i] - 2 * samples[i - 1] + samples[i - 2]
                    3 -> samples[i] - 3 * samples[i - 1] + 3 * samples[i - 2] - samples[i - 3]
                    else -> samples[i] - 4 * samples[i - 1] + 6 * samples[i - 2] - 4 * samples[i - 3] + samples[i - 4]
                }
                scratch[i] = r
                absSum += abs(r).toLong()
            }
            if (absSum < bestAbsSum) {
                bestAbsSum = absSum
                bestOrder = order
                System.arraycopy(scratch, order, residuals, order, blockSize - order)
            }
        }

        val residualCount = blockSize - bestOrder
        var bestK = 0
        var bestRiceBits = Long.MAX_VALUE
        var maxQuotientAtBestK = Int.MAX_VALUE

        if (residualCount > 0) {
            for (k in 0..14) {
                var bits = 0L
                var maxQ = 0
                for (i in bestOrder until blockSize) {
                    val r = residuals[i]
                    val u = if (r >= 0) (r shl 1) else ((-r shl 1) - 1)
                    val q = u ushr k
                    if (q > maxQ) maxQ = q
                    bits += q.toLong() + 1L + k.toLong()
                    if (bits >= bestRiceBits) break
                }
                if (bits < bestRiceBits) {
                    bestRiceBits = bits
                    bestK = k
                    maxQuotientAtBestK = maxQ
                }
            }
        } else {
            bestRiceBits = 0L
            maxQuotientAtBestK = 0
        }

        val fixedTotalBits = 8L + (bestOrder * 16L) + 10L + bestRiceBits
        val verbatimTotalBits = 8L + (blockSize * 16L)

        if (fixedTotalBits < verbatimTotalBits && maxQuotientAtBestK <= 4096) {
            // FIXED subframe type = 001xxx -> (0x08 + order) << 1
            bitWriter.writeBits((0x08 + bestOrder) shl 1, 8)
            for (i in 0 until bestOrder) {
                bitWriter.writeBits(samples[i] and 0xFFFF, 16)
            }
            bitWriter.writeBits(0, 2) // Rice coding method 00 (4-bit Rice parameter)
            bitWriter.writeBits(0, 4) // partition order 0
            bitWriter.writeBits(bestK, 4) // Rice parameter k
            val remMask = (1 shl bestK) - 1
            for (i in bestOrder until blockSize) {
                val r = residuals[i]
                val u = if (r >= 0) (r shl 1) else ((-r shl 1) - 1)
                val q = u ushr bestK
                bitWriter.writeUnary(q)
                if (bestK > 0) {
                    bitWriter.writeBits(u and remMask, bestK)
                }
            }
        } else {
            // Verbatim fallback when residuals cannot be compressed
            bitWriter.writeBits(0x02, 8)
            for (i in 0 until blockSize) {
                bitWriter.writeBits(samples[i] and 0xFFFF, 16)
            }
        }
    }

    private class FlacBitWriter(initialCapacity: Int) {
        private var buf = ByteArray(initialCapacity)
        private var bytePos = 0
        private var currentByte = 0
        private var bitCount = 0

        fun reset() {
            bytePos = 0
            currentByte = 0
            bitCount = 0
        }

        fun writeBytes(bytes: ByteArray) {
            for (b in bytes) writeBits(b.toInt() and 0xFF, 8)
        }

        fun writeBits(value: Int, count: Int) {
            var remaining = count
            while (remaining > 0) {
                val take = minOf(remaining, 8 - bitCount)
                val shift = remaining - take
                val bits = (value ushr shift) and ((1 shl take) - 1)
                currentByte = (currentByte shl take) or bits
                bitCount += take
                remaining -= take
                if (bitCount == 8) {
                    ensureCapacity(bytePos + 1)
                    buf[bytePos++] = currentByte.toByte()
                    currentByte = 0
                    bitCount = 0
                }
            }
        }

        fun writeUnary(zeroCount: Int) {
            var zeros = zeroCount
            while (zeros >= 8) {
                writeBits(0, 8)
                zeros -= 8
            }
            if (zeros > 0) writeBits(0, zeros)
            writeBits(1, 1)
        }

        fun alignToByte() {
            if (bitCount > 0) {
                currentByte = currentByte shl (8 - bitCount)
                ensureCapacity(bytePos + 1)
                buf[bytePos++] = currentByte.toByte()
                currentByte = 0
                bitCount = 0
            }
        }

        fun toByteArray(): ByteArray = buf.copyOf(bytePos)

        private fun ensureCapacity(needed: Int) {
            if (needed > buf.size) {
                buf = buf.copyOf(maxOf(buf.size * 2, needed))
            }
        }
    }

    /**
     * Pure-Java LAME (`de.sciss.jump3r.mp3.Lame`) CBR 320 kbps MP3 encoder without `javax.sound`.
     */
    fun encodePcmToMp3(pcm: PcmAudioData, outFile: File, bitrateKbps: Int = 320) {
        val channels = pcm.channelCount.coerceIn(1, 2)
        val lame = Lame()
        val ga = GainAnalysis()
        val bs = BitStream()
        val presets = Presets()
        val qupvt = QuantizePVT()
        val qu = Quantize()
        val vbr = VBRTag()
        val ver = Version()
        val id3 = ID3Tag()
        val rv = Reservoir()
        val tak = Takehiro()
        val parse = Parse()
        val mpg = MPGLib()
        val intf = Interface()
        val common = Common()

        lame.setModules(ga, bs, presets, qupvt, qu, vbr, ver, id3, mpg)
        bs.setModules(ga, mpg, ver, vbr)
        id3.setModules(bs, ver)
        presets.setModules(lame)
        qu.setModules(bs, rv, qupvt, tak)
        qupvt.setModules(tak, rv, lame.enc.psy)
        rv.setModules(bs)
        tak.setModules(qupvt)
        vbr.setModules(lame, bs, ver)
        parse.setModules(ver, id3, presets)
        mpg.setModules(intf, common)
        intf.setModules(vbr, common)

        val gfp = lame.lame_init()
        gfp.num_channels = channels
        gfp.in_samplerate = pcm.sampleRate
        gfp.out_samplerate = pcm.sampleRate
        gfp.mode = if (channels == 1) MPEGMode.MONO else MPEGMode.JOINT_STEREO
        gfp.VBR = VbrMode.vbr_off
        gfp.brate = bitrateKbps
        gfp.quality = 2
        id3.id3tag_init(gfp)
        gfp.write_id3tag_automatic = false
        gfp.findReplayGain = false
        val initResult = lame.lame_init_params(gfp)
        require(initResult >= 0) { "Inisialisasi encoder LAME gagal ($initResult)" }

        try {
            val bytesPerFrame = channels * 2
            val totalSamples = pcm.pcm16Le.size / bytesPerFrame
            val chunkSize = 1152
            val left = IntArray(chunkSize)
            val right = IntArray(chunkSize)
            val mp3OutBuf = ByteArray((1.25 * chunkSize + 7200).toInt())

            BufferedOutputStream(FileOutputStream(outFile)).use { out ->
                var pos = 0
                while (pos < totalSamples) {
                    val count = minOf(chunkSize, totalSamples - pos)
                    for (i in 0 until count) {
                        val base = (pos + i) * bytesPerFrame
                        val lSample = readLeShort(pcm.pcm16Le, base).toInt() shl 16
                        left[i] = lSample
                        right[i] = if (channels == 2) {
                            readLeShort(pcm.pcm16Le, base + 2).toInt() shl 16
                        } else {
                            lSample
                        }
                    }
                    val encoded = lame.lame_encode_buffer_int(
                        gfp,
                        left,
                        right,
                        count,
                        mp3OutBuf,
                        0,
                        mp3OutBuf.size
                    )
                    require(encoded >= 0) { "LAME encode gagal ($encoded)" }
                    if (encoded > 0) out.write(mp3OutBuf, 0, encoded)
                    pos += count
                }

                val flushed = lame.lame_encode_flush(gfp, mp3OutBuf, 0, mp3OutBuf.size)
                if (flushed > 0) out.write(mp3OutBuf, 0, flushed)
            }
        } finally {
            lame.lame_close(gfp)
        }
    }

    fun encodePcmToM4a(pcm: PcmAudioData, outFile: File) {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            pcm.sampleRate,
            pcm.channelCount
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 256_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
        }
        encodeWithMediaCodecAndMuxer(
            pcm = pcm,
            mimeType = MediaFormat.MIMETYPE_AUDIO_AAC,
            encoderFormat = format,
            muxerOutputFormat = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
            outFile = outFile
        )
    }

    fun encodePcmToOpus(pcm: PcmAudioData, outFile: File) {
        val opusPcm = resamplePcm16(pcm, 48_000)
        val opusHead = buildOpusHeadCsd(channelCount = opusPcm.channelCount, sampleRate = 48_000)
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_OPUS,
            48_000,
            opusPcm.channelCount
        ).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 160_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
        }
        encodeWithMediaCodecAndMuxer(
            pcm = opusPcm,
            mimeType = MediaFormat.MIMETYPE_AUDIO_OPUS,
            encoderFormat = format,
            muxerOutputFormat = MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG,
            outFile = outFile,
            fallbackCsd0 = opusHead
        )
    }

    /**
     * Builds a 19-byte RFC 7845 `OpusHead` Codec Specific Data (`csd-0`) header.
     */
    fun buildOpusHeadCsd(
        channelCount: Int,
        sampleRate: Int = 48_000,
        preSkip: Int = 312
    ): ByteArray {
        val channels = channelCount.coerceIn(1, 255)
        return ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusHead".toByteArray(StandardCharsets.US_ASCII))
            put(1.toByte()) // version
            put(channels.toByte())
            putShort(preSkip.toShort())
            putInt(sampleRate)
            putShort(0.toShort()) // output gain
            put(0.toByte()) // mapping family 0
        }.array()
    }

    private fun encodeWithMediaCodecAndMuxer(
        pcm: PcmAudioData,
        mimeType: String,
        encoderFormat: MediaFormat,
        muxerOutputFormat: Int,
        outFile: File,
        fallbackCsd0: ByteArray? = null
    ) {
        val codec = MediaCodec.createEncoderByType(mimeType)
        val muxer = MediaMuxer(outFile.absolutePath, muxerOutputFormat)
        var muxerStarted = false
        var capturedCodecConfig: ByteArray? = null
        try {
            codec.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            val bytesPerFrame = pcm.channelCount * 2
            var offset = 0
            var totalFramesFed = 0L
            var inputDone = false
            var outputDone = false
            var trackIndex = -1

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        inBuf.clear()
                        if (offset >= pcm.pcm16Le.size) {
                            val ptsUs = (totalFramesFed * 1_000_000L) / pcm.sampleRate.toLong()
                            codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val maxBytes = minOf(inBuf.remaining(), pcm.pcm16Le.size - offset)
                            val alignedBytes = maxBytes - (maxBytes % bytesPerFrame)
                            inBuf.put(pcm.pcm16Le, offset, alignedBytes)
                            val ptsUs = (totalFramesFed * 1_000_000L) / pcm.sampleRate.toLong()
                            codec.queueInputBuffer(inIdx, 0, alignedBytes, ptsUs, 0)
                            offset += alignedBytes
                            totalFramesFed += (alignedBytes / bytesPerFrame).toLong()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            val outFormat = codec.outputFormat
                            ensureMuxerCsd0(outFormat, capturedCodecConfig, fallbackCsd0)
                            trackIndex = muxer.addTrack(outFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (isConfig && bufferInfo.size > 0 && outBuf != null) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val csd = ByteArray(bufferInfo.size)
                            outBuf.get(csd)
                            capturedCodecConfig = csd
                        } else if (!isConfig && bufferInfo.size > 0 && outBuf != null && muxerStarted) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(trackIndex, outBuf, bufferInfo)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    private fun ensureMuxerCsd0(
        outFormat: MediaFormat,
        capturedCodecConfig: ByteArray?,
        fallbackCsd0: ByteArray?
    ) {
        if (fallbackCsd0 == null) return
        val existing = outFormat.getByteBuffer("csd-0")
        if (existing != null && existing.remaining() >= fallbackCsd0.size) return

        val csdToUse = if (capturedCodecConfig != null && capturedCodecConfig.size >= fallbackCsd0.size) {
            capturedCodecConfig
        } else {
            fallbackCsd0
        }
        outFormat.setByteBuffer("csd-0", ByteBuffer.wrap(csdToUse))
    }

    private fun flacSampleRateCode(sampleRate: Int): Int {
        return when (sampleRate) {
            88_200 -> 0x01
            176_400 -> 0x02
            192_000 -> 0x03
            8_000 -> 0x04
            16_000 -> 0x05
            22_050 -> 0x06
            24_000 -> 0x07
            32_000 -> 0x08
            44_100 -> 0x09
            48_000 -> 0x0A
            96_000 -> 0x0B
            else -> if (sampleRate % 10 == 0) 0x0E else 0x00
        }
    }

    private fun writeFlacUtf8Number(out: ByteArrayOutputStream, value: Long) {
        when {
            value < 0x80L -> out.write(value.toInt())
            value < 0x800L -> {
                out.write(0xC0 or ((value ushr 6).toInt() and 0x1F))
                out.write(0x80 or (value.toInt() and 0x3F))
            }
            value < 0x10000L -> {
                out.write(0xE0 or ((value ushr 12).toInt() and 0x0F))
                out.write(0x80 or ((value ushr 6).toInt() and 0x3F))
                out.write(0x80 or (value.toInt() and 0x3F))
            }
            else -> {
                out.write(0xF0 or ((value ushr 18).toInt() and 0x07))
                out.write(0x80 or ((value ushr 12).toInt() and 0x3F))
                out.write(0x80 or ((value ushr 6).toInt() and 0x3F))
                out.write(0x80 or (value.toInt() and 0x3F))
            }
        }
    }

    internal fun computeFlacCrc8(bytes: ByteArray): Int {
        var crc = 0
        for (b in bytes) {
            crc = FLAC_CRC8_TABLE[(crc xor (b.toInt() and 0xFF)) and 0xFF]
        }
        return crc
    }

    internal fun computeFlacCrc16(bytes: ByteArray): Int {
        var crc = 0
        for (b in bytes) {
            crc = ((crc shl 8) xor FLAC_CRC16_TABLE[((crc ushr 8) xor (b.toInt() and 0xFF)) and 0xFF]) and 0xFFFF
        }
        return crc
    }

    private fun readLeShort(src: ByteArray, offset: Int): Short {
        val lo = src[offset].toInt() and 0xFF
        val hi = src[offset + 1].toInt()
        return ((hi shl 8) or lo).toShort()
    }

    private fun writeLeShort(out: BufferedOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }

    private fun writeLeInt(out: BufferedOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }
}
