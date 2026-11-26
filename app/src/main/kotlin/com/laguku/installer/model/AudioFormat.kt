package com.laguku.installer.model

enum class AudioFormat(
    val displayName: String,
    val extension: String,
    val mimeType: String,
    val bitrateProfile: String,
    val containerSpec: String
) {
    FLAC(
        displayName = "FLAC",
        extension = "flac",
        mimeType = "audio/flac",
        bitrateProfile = "Lossless 16-bit / 24-bit",
        containerSpec = "Vorbis Comment + Picture Block"
    ),
    MP3(
        displayName = "MP3",
        extension = "mp3",
        mimeType = "audio/mpeg",
        bitrateProfile = "CBR 320 kbps (LAME)",
        containerSpec = "ID3v2.4 (UTF-8)"
    ),
    M4A(
        displayName = "M4A / AAC",
        extension = "m4a",
        mimeType = "audio/mp4",
        bitrateProfile = "AAC-LC 256 kbps / ALAC",
        containerSpec = "MP4 / iTunes Atoms"
    ),
    OPUS(
        displayName = "OPUS",
        extension = "opus",
        mimeType = "audio/opus",
        bitrateProfile = "VBR 160 kbps (Transparan)",
        containerSpec = "Ogg Vorbis Comment"
    ),
    WAV(
        displayName = "WAV",
        extension = "wav",
        mimeType = "audio/wav",
        bitrateProfile = "Uncompressed PCM 16-bit",
        containerSpec = "RIFF INFO + ID3v2 Chunk"
    );

    companion object {
        fun fromExtension(ext: String): AudioFormat? {
            val normalized = ext.trim().removePrefix(".").lowercase()
            return entries.firstOrNull { it.extension == normalized }
        }
    }
}
