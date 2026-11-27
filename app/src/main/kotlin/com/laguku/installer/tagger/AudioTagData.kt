package com.laguku.installer.tagger

import com.laguku.installer.lyrics.SyncedLyricLine

data class AudioTagData(
    val title: String,
    val artist: String,
    val album: String,
    val date: String = "",
    val lyrics: String = "",
    val syncedLyrics: List<SyncedLyricLine> = emptyList(),
    val coverArtBytes: ByteArray? = null,
    val coverArtMimeType: String = "image/jpeg",
    val replayGainTrackGain: String = "",
    val replayGainTrackPeak: String = ""
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioTagData) return false
        return title == other.title &&
            artist == other.artist &&
            album == other.album &&
            date == other.date &&
            lyrics == other.lyrics &&
            syncedLyrics == other.syncedLyrics &&
            coverArtMimeType == other.coverArtMimeType &&
            replayGainTrackGain == other.replayGainTrackGain &&
            replayGainTrackPeak == other.replayGainTrackPeak &&
            (coverArtBytes contentEquals other.coverArtBytes)
    }

    override fun hashCode(): Int {
        var result = title.hashCode()
        result = 31 * result + artist.hashCode()
        result = 31 * result + album.hashCode()
        result = 31 * result + date.hashCode()
        result = 31 * result + lyrics.hashCode()
        result = 31 * result + syncedLyrics.hashCode()
        result = 31 * result + coverArtMimeType.hashCode()
        result = 31 * result + replayGainTrackGain.hashCode()
        result = 31 * result + replayGainTrackPeak.hashCode()
        result = 31 * result + (coverArtBytes?.contentHashCode() ?: 0)
        return result
    }
}
