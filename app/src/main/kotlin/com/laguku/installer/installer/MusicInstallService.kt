package com.laguku.installer.installer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.laguku.installer.lyrics.LyricFetcher
import com.laguku.installer.lyrics.LyricLineInput
import com.laguku.installer.lyrics.LyricMetadata
import com.laguku.installer.lyrics.LyricTranslator
import com.laguku.installer.lyrics.RomanizerEngine
import com.laguku.installer.lyrics.ThreeLayerLyricFormatter
import com.laguku.installer.lyrics.YoutubeSubtitleFetcher
import com.laguku.installer.model.AudioFormat
import com.laguku.installer.model.InstallState
import com.laguku.installer.model.InstallTask
import com.laguku.installer.tagger.AudioTagData
import com.laguku.installer.tagger.FlacVorbisTagger
import com.laguku.installer.tagger.Id3v2Tagger
import com.laguku.installer.tagger.Mp4AtomTagger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Background `ForegroundService` (`dataSync`) that orchestrates metadata lookup,
 * 1:1 square high-res artwork processing, 3-layer lyric building, container tagging,
 * and `MediaStoreInstaller` publication while emitting live progress via `StateFlow`.
 */
class MusicInstallService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobCount = AtomicInteger(0)
    private val lyricFetcher = LyricFetcher()
    private val lyricTranslator = LyricTranslator()
    private val youtubeSubtitleFetcher = YoutubeSubtitleFetcher()
    private val spotifyLinkResolver = SpotifyLinkResolver()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val retagUriString = intent?.getStringExtra(EXTRA_RETAG_URI)?.trim().orEmpty()
        if (retagUriString.isNotEmpty()) {
            val retagUri = Uri.parse(retagUriString)
            val displayName = resolveDocumentDisplayName(retagUri) ?: "Audio Lokal"
            val guess = parseTrackGuess(displayName.substringBeforeLast('.'))
            val taskId = UUID.randomUUID().toString()
            val newTask = InstallTask(
                id = taskId,
                queryOrUrl = retagUriString,
                title = guess.title,
                artist = guess.artist,
                format = AudioFormat.M4A,
                state = InstallState.Queued,
                progressPercent = 0
            )
            _tasks.update { listOf(newTask) + it }
            promoteForeground("Re-tag ${guess.title}...", 0)
            activeJobCount.incrementAndGet()
            serviceScope.launch {
                try {
                    runLocalRetagPipeline(taskId, retagUri, displayName)
                } finally {
                    if (activeJobCount.decrementAndGet() <= 0) {
                        stopForeground(STOP_FOREGROUND_DETACH)
                        stopSelf()
                    }
                }
            }
            return START_NOT_STICKY
        }

        val queryOrUrl = intent?.getStringExtra(EXTRA_QUERY_OR_URL)?.trim().orEmpty()
        val formatName = intent?.getStringExtra(EXTRA_FORMAT) ?: AudioFormat.FLAC.name
        val format = runCatching { AudioFormat.valueOf(formatName) }.getOrDefault(AudioFormat.FLAC)

        if (queryOrUrl.isEmpty()) {
            if (activeJobCount.get() == 0) stopSelf(startId)
            return START_NOT_STICKY
        }

        if (SpotifyLinkResolver.isSpotifyUrl(queryOrUrl)) {
            promoteForeground("Mengurai tautan Spotify...", 0)
            activeJobCount.incrementAndGet()
            serviceScope.launch {
                try {
                    handleSpotifyCollectionOrTrack(queryOrUrl, format)
                } finally {
                    if (activeJobCount.decrementAndGet() <= 0) {
                        stopForeground(STOP_FOREGROUND_DETACH)
                        stopSelf()
                    }
                }
            }
            return START_NOT_STICKY
        }

        val initialGuess = parseTrackGuess(queryOrUrl)
        val taskId = UUID.randomUUID().toString()
        val newTask = InstallTask(
            id = taskId,
            queryOrUrl = queryOrUrl,
            title = initialGuess.title,
            artist = initialGuess.artist,
            format = format,
            state = InstallState.Queued,
            progressPercent = 0
        )

        _tasks.update { listOf(newTask) + it }
        promoteForeground("Menyiapkan ${initialGuess.title}...", 0)
        activeJobCount.incrementAndGet()

        serviceScope.launch {
            try {
                runInstallPipeline(taskId, queryOrUrl, format)
            } finally {
                if (activeJobCount.decrementAndGet() <= 0) {
                    stopForeground(STOP_FOREGROUND_DETACH)
                    stopSelf()
                }
            }
        }

        return START_NOT_STICKY
    }

    private fun handleSpotifyCollectionOrTrack(spotifyUrl: String, format: AudioFormat) {
        val prefs = getSharedPreferences(FullAudioResolver.PREFS_NAME, MODE_PRIVATE)
        val clientId = prefs.getString(SpotifyLinkResolver.KEY_SPOTIFY_CLIENT_ID, null)
        val clientSecret = prefs.getString(SpotifyLinkResolver.KEY_SPOTIFY_CLIENT_SECRET, null)
        val tracks = spotifyLinkResolver.resolveTracks(spotifyUrl, clientId, clientSecret)

        if (tracks.isEmpty()) {
            val failedId = UUID.randomUUID().toString()
            _tasks.update {
                listOf(
                    InstallTask(
                        id = failedId,
                        queryOrUrl = spotifyUrl,
                        title = "Tautan Spotify",
                        artist = "Spotify",
                        format = format,
                        state = InstallState.Failed("Gagal mengurai metadata Spotify: $spotifyUrl"),
                        progressPercent = 0
                    )
                ) + it
            }
            return
        }

        val queuedPairs = tracks.map { item ->
            val id = UUID.randomUUID().toString()
            val task = InstallTask(
                id = id,
                queryOrUrl = item.canonicalUrl.ifBlank { item.searchQuery },
                title = item.title,
                artist = item.artist.ifBlank { "Laguku Artist" },
                format = format,
                state = InstallState.Queued,
                progressPercent = 0
            )
            id to item to task
        }

        _tasks.update { existing ->
            queuedPairs.map { it.second }.reversed() + existing
        }

        for ((idAndItem, _) in queuedPairs) {
            val (taskId, item) = idAndItem
            runInstallPipeline(
                taskId = taskId,
                queryOrUrl = item.searchQuery,
                format = format,
                preResolvedSpotify = item
            )
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun runInstallPipeline(
        taskId: String,
        queryOrUrl: String,
        format: AudioFormat,
        preResolvedSpotify: SpotifyTrackItem? = null
    ) {
        val tempFiles = ArrayList<File>()
        try {
            updateTask(taskId, InstallState.ResolvingMetadata, 12)
            updateNotification("Mengambil metadata...", 12)
            val spotifyItem = preResolvedSpotify ?: if (SpotifyLinkResolver.isSpotifyUrl(queryOrUrl)) {
                val prefs = getSharedPreferences(FullAudioResolver.PREFS_NAME, MODE_PRIVATE)
                spotifyLinkResolver.resolveTracks(
                    url = queryOrUrl,
                    clientId = prefs.getString(SpotifyLinkResolver.KEY_SPOTIFY_CLIENT_ID, null),
                    clientSecret = prefs.getString(SpotifyLinkResolver.KEY_SPOTIFY_CLIENT_SECRET, null)
                ).firstOrNull()
            } else {
                null
            }
            val effectiveQuery = spotifyItem?.searchQuery ?: queryOrUrl
            val resolved = resolveMetadata(effectiveQuery, spotifyItem)
            _tasks.update { list ->
                list.map {
                    if (it.id == taskId) it.copy(title = resolved.title, artist = resolved.artist) else it
                }
            }

            val resolvedStream = resolvePlayableAudioStream(
                queryOrUrl = effectiveQuery,
                resolved = resolved,
                targetDurationMs = spotifyItem?.durationMs,
                isrc = spotifyItem?.isrc
            )
            val audioSourceUrl = resolvedStream?.url
                ?: throw IllegalStateException(
                    "Sumber audio nyata tidak ditemukan untuk \"${resolved.title}\". " +
                        "Tempel tautan audio langsung atau judul lagu yang tersedia."
                )

            updateTask(taskId, InstallState.FetchingLyrics, 28)
            updateNotification("Menyusun lirik 3 lapis...", 28)
            val lyricPackage = buildThreeLayerLyrics(resolved, resolvedStream.subtitleUrl)

            updateTask(taskId, InstallState.Downloading(45), 45)
            updateNotification("Mengunduh & mengonversi ${format.displayName}...", 45)
            val coverResult = fetchAndCropSquareCover(resolved.coverUrl, resolved.title)
            _tasks.update { list ->
                list.map { if (it.id == taskId) it.copy(dominantColor = coverResult.dominantColor) else it }
            }

            val audioResult = AudioPipelineProcessor.processAudioWithAnalysis(
                sourceUrl = audioSourceUrl,
                targetFormat = format,
                workDir = cacheDir,
                taskId = taskId
            ) { pct ->
                val mapped = 45 + (pct * 30 / 100)
                updateTask(taskId, InstallState.Downloading(mapped), mapped)
            }
            val tempAudio = audioResult.file
            tempFiles.add(tempAudio)

            updateTask(taskId, InstallState.Tagging, 80)
            updateNotification("Menanamkan tag & sampul 1:1...", 80)
            val tagData = AudioTagData(
                title = resolved.title,
                artist = resolved.artist,
                album = resolved.album,
                date = resolved.year,
                lyrics = lyricPackage.lrcText,
                syncedLyrics = lyricPackage.syncedLines,
                coverArtBytes = coverResult.jpegBytes,
                coverArtMimeType = "image/jpeg",
                replayGainTrackGain = audioResult.replayGain?.trackGainDb.orEmpty(),
                replayGainTrackPeak = audioResult.replayGain?.trackPeak.orEmpty()
            )
            injectBinaryTags(tempAudio, format, tagData)

            updateTask(taskId, InstallState.Installing, 92)
            updateNotification("Memasang ke Music/Laguku/...", 92)
            val baseName = "${resolved.artist} - ${resolved.title}"
            val installed = MediaStoreInstaller.install(
                context = applicationContext,
                tempAudioFile = tempAudio,
                baseFileName = baseName,
                format = format,
                lrcContent = lyricPackage.lrcText,
                title = resolved.title,
                artist = resolved.artist,
                album = resolved.album,
                ttmlContent = lyricPackage.ttmlText,
                duplicatePolicy = DuplicatePolicy.REPLACE_OR_UPGRADE,
                extraTempFiles = tempFiles,
                taskId = taskId
            )

            updateTask(
                taskId,
                InstallState.Completed(
                    audioUri = installed.audioUri.toString(),
                    lrcFileName = installed.lrcFileName
                ),
                100
            )
            updateNotification("Selesai: ${installed.audioFileName}", 100)
        } catch (t: Throwable) {
            MediaStoreInstaller.cleanupTempFiles(cacheDir, tempFiles, taskId)
            val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            updateTask(taskId, InstallState.Failed(msg), 0)
            updateNotification("Gagal: $msg", 0)
        }
    }

    private data class CoverArtworkResult(
        val jpegBytes: ByteArray,
        val dominantColor: Int
    )

    private fun runLocalRetagPipeline(
        taskId: String,
        sourceUri: Uri,
        displayName: String
    ) {
        val tempFiles = ArrayList<File>()
        try {
            updateTask(taskId, InstallState.ResolvingMetadata, 12)
            updateNotification("Membaca berkas audio lokal...", 12)

            val rawCopy = File(cacheDir, "laguku_tmp_${taskId}_local_src")
            tempFiles.add(rawCopy)
            contentResolver.openInputStream(sourceUri)?.use { input ->
                rawCopy.outputStream().use { out -> input.copyTo(out) }
            } ?: throw IllegalStateException("Tidak dapat membuka berkas audio lokal.")

            val format = AudioPipelineProcessor.detectContainerFormat(rawCopy)
                ?: detectFormatFromNameOrMime(displayName, contentResolver.getType(sourceUri))
                ?: throw IllegalArgumentException("Format audio lokal tidak didukung: $displayName")

            val retriever = MediaMetadataRetriever()
            var embeddedTitle = ""
            var embeddedArtist = ""
            try {
                retriever.setDataSource(rawCopy.absolutePath)
                embeddedTitle = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE).orEmpty().trim()
                embeddedArtist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST).orEmpty().trim()
            } catch (_: Throwable) {
            } finally {
                runCatching { retriever.release() }
            }

            val seedQuery = when {
                embeddedArtist.isNotEmpty() && embeddedTitle.isNotEmpty() -> "$embeddedArtist - $embeddedTitle"
                embeddedTitle.isNotEmpty() -> embeddedTitle
                else -> displayName.substringBeforeLast('.')
            }
            val resolved = resolveMetadata(seedQuery)
            _tasks.update { list ->
                list.map {
                    if (it.id == taskId) {
                        it.copy(title = resolved.title, artist = resolved.artist, format = format)
                    } else {
                        it
                    }
                }
            }

            updateTask(taskId, InstallState.FetchingLyrics, 35)
            updateNotification("Menyusun lirik 3 lapis & sampul 1:1...", 35)
            val lyricPackage = buildThreeLayerLyrics(resolved, null)
            val coverResult = fetchAndCropSquareCover(resolved.coverUrl, resolved.title)
            _tasks.update { list ->
                list.map { if (it.id == taskId) it.copy(dominantColor = coverResult.dominantColor) else it }
            }

            updateTask(taskId, InstallState.Downloading(62), 62)
            updateNotification("Menganalisis ReplayGain & menanamkan tag...", 62)
            val replayGain = runCatching {
                val pcm = AudioPipelineProcessor.decodeToPcm16(rawCopy)
                AudioPipelineProcessor.calculateReplayGain(pcm)
            }.getOrNull()

            val workingFile = File(cacheDir, "laguku_tmp_${taskId}_retagged.${format.extension}")
            tempFiles.add(workingFile)
            rawCopy.copyTo(workingFile, overwrite = true)

            updateTask(taskId, InstallState.Tagging, 80)
            val tagData = AudioTagData(
                title = resolved.title,
                artist = resolved.artist,
                album = resolved.album,
                date = resolved.year,
                lyrics = lyricPackage.lrcText,
                syncedLyrics = lyricPackage.syncedLines,
                coverArtBytes = coverResult.jpegBytes,
                coverArtMimeType = "image/jpeg",
                replayGainTrackGain = replayGain?.trackGainDb.orEmpty(),
                replayGainTrackPeak = replayGain?.trackPeak.orEmpty()
            )
            injectBinaryTags(workingFile, format, tagData)

            updateTask(taskId, InstallState.Installing, 92)
            updateNotification("Memasang ke Music/Laguku/...", 92)
            val baseName = "${resolved.artist} - ${resolved.title}"
            val installed = MediaStoreInstaller.install(
                context = applicationContext,
                tempAudioFile = workingFile,
                baseFileName = baseName,
                format = format,
                lrcContent = lyricPackage.lrcText,
                title = resolved.title,
                artist = resolved.artist,
                album = resolved.album,
                ttmlContent = lyricPackage.ttmlText,
                duplicatePolicy = DuplicatePolicy.REPLACE_OR_UPGRADE,
                extraTempFiles = tempFiles,
                taskId = taskId
            )

            updateTask(
                taskId,
                InstallState.Completed(
                    audioUri = installed.audioUri.toString(),
                    lrcFileName = installed.lrcFileName
                ),
                100
            )
            updateNotification("Re-tag selesai: ${installed.audioFileName}", 100)
        } catch (t: Throwable) {
            MediaStoreInstaller.cleanupTempFiles(cacheDir, tempFiles, taskId)
            val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            updateTask(taskId, InstallState.Failed(msg), 0)
            updateNotification("Gagal re-tag: $msg", 0)
        }
    }

    private fun resolveDocumentDisplayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull() ?: uri.lastPathSegment
    }

    private fun detectFormatFromNameOrMime(fileName: String, mimeType: String?): AudioFormat? {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val mime = mimeType?.lowercase().orEmpty()
        return when {
            ext == "flac" || mime.contains("flac") -> AudioFormat.FLAC
            ext == "mp3" || mime.contains("mpeg") -> AudioFormat.MP3
            ext == "m4a" || ext == "mp4" || mime.contains("mp4") || mime.contains("aac") -> AudioFormat.M4A
            ext == "opus" || ext == "ogg" || mime.contains("opus") || mime.contains("ogg") -> AudioFormat.OPUS
            ext == "wav" || mime.contains("wav") -> AudioFormat.WAV
            else -> null
        }
    }

    private data class ResolvedTrackMetadata(
        val title: String,
        val artist: String,
        val album: String,
        val year: String,
        val coverUrl: String?,
        val previewAudioUrl: String? = null
    )

    private data class LyricBundle(
        val lrcText: String,
        val ttmlText: String,
        val syncedLines: List<com.laguku.installer.lyrics.SyncedLyricLine>
    )

    private fun parseTrackGuess(queryOrUrl: String): ResolvedTrackMetadata {
        val cleaned = if (queryOrUrl.startsWith("http://") || queryOrUrl.startsWith("https://")) {
            val rawPath = runCatching { URL(queryOrUrl).path }.getOrDefault("")
            rawPath.substringAfterLast('/')
                .substringBeforeLast('.')
                .replace('-', ' ')
                .replace('_', ' ')
                .ifBlank { "Laguku Track" }
        } else {
            queryOrUrl
        }

        val dashSplit = cleaned.split(" - ", limit = 2)
        return if (dashSplit.size == 2) {
            ResolvedTrackMetadata(
                title = dashSplit[1].trim().ifEmpty { "Unknown Title" },
                artist = dashSplit[0].trim().ifEmpty { "Laguku Artist" },
                album = "Laguku Singles",
                year = "2026",
                coverUrl = null
            )
        } else {
            ResolvedTrackMetadata(
                title = cleaned.trim().ifEmpty { "Unknown Title" },
                artist = "Laguku Artist",
                album = "Laguku Singles",
                year = "2026",
                coverUrl = null
            )
        }
    }

    private fun resolveMetadata(
        queryOrUrl: String,
        spotifyItem: SpotifyTrackItem? = null
    ): ResolvedTrackMetadata {
        val guess = if (spotifyItem != null) {
            ResolvedTrackMetadata(
                title = spotifyItem.title,
                artist = spotifyItem.artist.ifBlank { "Laguku Artist" },
                album = spotifyItem.album.ifBlank { "Laguku Singles" },
                year = "2026",
                coverUrl = spotifyItem.coverUrl
            )
        } else {
            parseTrackGuess(queryOrUrl)
        }
        val searchTerm = if (guess.artist != "Laguku Artist") {
            "${guess.artist} ${guess.title}"
        } else {
            guess.title
        }

        return queryItunesMetadata(searchTerm, country = null, fallback = guess)
            ?: queryItunesMetadata(searchTerm, country = "ID", fallback = guess)
            ?: guess
    }

    private fun queryItunesMetadata(
        searchTerm: String,
        country: String?,
        fallback: ResolvedTrackMetadata
    ): ResolvedTrackMetadata? {
        val candidate = queryItunesCandidates(searchTerm, country, limit = 1).firstOrNull() ?: return null
        return ResolvedTrackMetadata(
            title = candidate.title.ifBlank { fallback.title },
            artist = candidate.artist.ifBlank { fallback.artist },
            album = candidate.album.ifBlank { fallback.album },
            year = candidate.year.ifBlank { fallback.year },
            coverUrl = candidate.coverUrl ?: fallback.coverUrl,
            previewAudioUrl = candidate.previewAudioUrl ?: fallback.previewAudioUrl
        )
    }

    private fun buildThreeLayerLyrics(
        meta: ResolvedTrackMetadata,
        subtitleUrl: String? = null
    ): LyricBundle {
        val lrclibResult = runCatching {
            lyricFetcher.fetchByMetadata(meta.title, meta.artist, meta.album)
                ?: lyricFetcher.search("${meta.artist} ${meta.title}").firstOrNull()
        }.getOrNull()

        val youtubeSubLines = if (
            lrclibResult?.syncedLyrics.isNullOrBlank() &&
            lrclibResult?.plainLyrics.isNullOrBlank() &&
            !subtitleUrl.isNullOrBlank()
        ) {
            youtubeSubtitleFetcher.fetchSubtitlesAsLines(subtitleUrl)
        } else {
            emptyList()
        }

        val parsedLines: List<LyricLineInput> = when {
            !lrclibResult?.syncedLyrics.isNullOrBlank() -> {
                LyricFetcher.parseRawLrc(lrclibResult!!.syncedLyrics!!)
            }
            !lrclibResult?.plainLyrics.isNullOrBlank() -> {
                lrclibResult!!.plainLyrics!!.lines()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .mapIndexed { idx, line ->
                        LyricLineInput(timestampMs = idx * 3500L, originalText = line)
                    }
            }
            youtubeSubLines.isNotEmpty() -> youtubeSubLines
            else -> {
                listOf(
                    LyricLineInput(
                        timestampMs = 0L,
                        originalText = "${meta.artist} - ${meta.title}",
                        translationId = "Dipasang oleh Laguku Music Installer"
                    )
                )
            }
        }

        val translatedLines = lyricTranslator.translateLinesToIndonesian(parsedLines)

        val lyricMeta = LyricMetadata(
            title = meta.title,
            artist = meta.artist,
            album = meta.album
        )
        val romanizer: (String) -> String? = { RomanizerEngine.romanizeIfNonLatin(it) }
        val lrcText = ThreeLayerLyricFormatter.formatLrc(
            metadata = lyricMeta,
            lines = translatedLines,
            romanizer = romanizer,
            interpolateWordTimestamps = true
        )
        val ttmlText = ThreeLayerLyricFormatter.formatToTtml(
            metadata = lyricMeta,
            lines = translatedLines,
            romanizer = romanizer
        )
        val synced = ThreeLayerLyricFormatter.toSyncedLyricLines(
            lines = translatedLines,
            romanizer = romanizer,
            interpolateWordTimestamps = true
        )
        return LyricBundle(lrcText, ttmlText, synced)
    }

    internal fun upgradeArtworkUrlToHighRes(url: String): String {
        return companionUpgradeArtworkUrl(url)
    }

    private fun fetchAndCropSquareCover(coverUrl: String?, title: String): CoverArtworkResult {
        val downloadedBitmap = if (!coverUrl.isNullOrBlank()) {
            runCatching {
                val conn = (URL(coverUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8_000
                    readTimeout = 8_000
                }
                try {
                    if (conn.responseCode in 200..299) {
                        conn.inputStream.use { BitmapFactory.decodeStream(it) }
                    } else {
                        null
                    }
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
        } else {
            null
        }

        val squareBitmap = if (downloadedBitmap != null) {
            val size = minOf(downloadedBitmap.width, downloadedBitmap.height)
            val x = (downloadedBitmap.width - size) / 2
            val y = (downloadedBitmap.height - size) / 2
            val cropped = Bitmap.createBitmap(downloadedBitmap, x, y, size, size)
            if (cropped !== downloadedBitmap) downloadedBitmap.recycle()
            if (size < 1000) {
                val scaled = Bitmap.createScaledBitmap(cropped, 1000, 1000, true)
                if (scaled !== cropped) cropped.recycle()
                scaled
            } else {
                cropped
            }
        } else {
            generateFallbackSquareArtwork(title)
        }

        val dominantColor = extractDominantColor(squareBitmap)
        val jpegBytes = ByteArrayOutputStream().use { out ->
            squareBitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
            squareBitmap.recycle()
            out.toByteArray()
        }
        return CoverArtworkResult(jpegBytes = jpegBytes, dominantColor = dominantColor)
    }

    private fun extractDominantColor(bitmap: Bitmap): Int {
        val scaled = Bitmap.createScaledBitmap(bitmap, 16, 16, true)
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        var count = 0L
        var fallbackR = 0L
        var fallbackG = 0L
        var fallbackB = 0L
        var total = 0L
        try {
            for (y in 0 until scaled.height) {
                for (x in 0 until scaled.width) {
                    val px = scaled.getPixel(x, y)
                    val r = Color.red(px)
                    val g = Color.green(px)
                    val b = Color.blue(px)
                    fallbackR += r; fallbackG += g; fallbackB += b; total++
                    val maxC = maxOf(r, g, b)
                    val minC = minOf(r, g, b)
                    if (maxC > 45 && (maxC - minC) > 18) {
                        sumR += r; sumG += g; sumB += b; count++
                    }
                }
            }
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
        return if (count > 0) {
            Color.rgb((sumR / count).toInt(), (sumG / count).toInt(), (sumB / count).toInt())
        } else if (total > 0) {
            Color.rgb((fallbackR / total).toInt(), (fallbackG / total).toInt(), (fallbackB / total).toInt())
        } else {
            Color.rgb(94, 158, 255)
        }
    }

    private fun generateFallbackSquareArtwork(title: String): Bitmap {
        val bmp = Bitmap.createBitmap(1000, 1000, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(29, 29, 32))
        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(94, 158, 255)
            alpha = 180
        }
        canvas.drawCircle(500f, 500f, 320f, accentPaint)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 180f
            textAlign = Paint.Align.CENTER
        }
        val initial = title.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "L"
        canvas.drawText(initial, 500f, 560f, textPaint)
        return bmp
    }

    private fun resolvePlayableAudioStream(
        queryOrUrl: String,
        resolved: ResolvedTrackMetadata,
        targetDurationMs: Long? = null,
        isrc: String? = null
    ): ResolvedAudioStream? {
        val isHttpUrl = queryOrUrl.startsWith("http://") || queryOrUrl.startsWith("https://")
        if (isHttpUrl && FullAudioResolver.extractVideoId(queryOrUrl) == null) {
            return ResolvedAudioStream(
                url = queryOrUrl,
                mimeType = "audio/mp4",
                bitrateBps = 0,
                durationSeconds = 0L,
                title = resolved.title,
                artist = resolved.artist,
                sourceInstance = "direct"
            )
        }
        val customBackend = getSharedPreferences(FullAudioResolver.PREFS_NAME, MODE_PRIVATE)
            .getString(FullAudioResolver.KEY_CUSTOM_BACKEND_URL, null)
        val resolver = FullAudioResolver(customBackendUrl = customBackend)
        val fullStream = resolver.resolveFullAudioStream(
            queryOrUrl = queryOrUrl,
            artistHint = resolved.artist,
            titleHint = resolved.title,
            targetDurationMs = targetDurationMs,
            isrc = isrc
        )
        if (fullStream != null) return fullStream

        val previewUrl = resolved.previewAudioUrl ?: return null
        return ResolvedAudioStream(
            url = previewUrl,
            mimeType = "audio/mp4",
            bitrateBps = 256_000,
            durationSeconds = 30L,
            title = resolved.title,
            artist = resolved.artist,
            sourceInstance = "itunes-preview"
        )
    }

    private fun injectBinaryTags(file: File, format: AudioFormat, tags: AudioTagData) {
        when (format) {
            AudioFormat.FLAC -> FlacVorbisTagger.writeFlacTags(file, tags)
            AudioFormat.OPUS -> FlacVorbisTagger.writeOpusTags(file, tags)
            AudioFormat.MP3 -> Id3v2Tagger.writeMp3Tags(file, tags)
            AudioFormat.WAV -> Id3v2Tagger.writeWavTags(file, tags)
            AudioFormat.M4A -> Mp4AtomTagger.writeMp4Tags(file, tags)
        }
    }

    private fun updateTask(taskId: String, newState: InstallState, progressPercent: Int) {
        _tasks.update { list ->
            list.map { task ->
                if (task.id == taskId) {
                    task.copy(state = newState, progressPercent = progressPercent)
                } else {
                    task
                }
            }
        }
    }

    private fun promoteForeground(text: String, progress: Int) {
        val notification = buildNotification(text, progress)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String, progress: Int) {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification(text, progress))
    }

    private fun buildNotification(text: String, progress: Int): Notification {
        val ongoing = progress in 1..99
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Laguku Music Installer")
            .setContentText(text)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress.coerceIn(0, 100), progress == 0)
            .build()
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Pemasangan Musik Laguku",
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val CHANNEL_ID = "laguku_install_channel"
        private const val NOTIFICATION_ID = 1001
        private const val EXTRA_QUERY_OR_URL = "extra_query_or_url"
        private const val EXTRA_FORMAT = "extra_format"
        private const val EXTRA_RETAG_URI = "extra_retag_uri"

        private val _tasks = MutableStateFlow<List<InstallTask>>(emptyList())
        val tasks: StateFlow<List<InstallTask>> = _tasks.asStateFlow()

        data class SearchCandidate(
            val title: String,
            val artist: String,
            val album: String,
            val year: String,
            val coverUrl: String?,
            val previewAudioUrl: String?
        )

        fun enqueue(context: Context, queryOrUrl: String, format: AudioFormat) {
            val intent = Intent(context, MusicInstallService::class.java).apply {
                putExtra(EXTRA_QUERY_OR_URL, queryOrUrl)
                putExtra(EXTRA_FORMAT, format.name)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun enqueueLocalRetag(context: Context, documentUri: Uri) {
            val intent = Intent(context, MusicInstallService::class.java).apply {
                putExtra(EXTRA_RETAG_URI, documentUri.toString())
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun searchCandidates(query: String): List<SearchCandidate> {
            val clean = query.trim()
            if (clean.isEmpty()) return emptyList()
            val primary = queryItunesCandidates(clean, country = null, limit = 5)
            return primary.ifEmpty { queryItunesCandidates(clean, country = "ID", limit = 5) }
        }

        internal fun companionUpgradeArtworkUrl(url: String): String {
            return url.replace(Regex("""\d+x\d+bb"""), "1000x1000bb")
        }

        private fun queryItunesCandidates(
            searchTerm: String,
            country: String?,
            limit: Int
        ): List<SearchCandidate> {
            return runCatching {
                val encoded = URLEncoder.encode(searchTerm, StandardCharsets.UTF_8.name())
                val countryParam = if (country != null) "&country=$country" else ""
                val url = "https://itunes.apple.com/search?term=$encoded$countryParam&entity=song&limit=$limit"
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5_000
                    readTimeout = 5_000
                    setRequestProperty("User-Agent", "LagukuMusicInstaller/1.0")
                }
                try {
                    if (conn.responseCode !in 200..299) return@runCatching emptyList()
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val root = JSONObject(body)
                    val results = root.optJSONArray("results") ?: return@runCatching emptyList()
                    val out = ArrayList<SearchCandidate>(results.length())
                    for (i in 0 until results.length()) {
                        val item = results.optJSONObject(i) ?: continue
                        val rawArtUrl = item.optString("artworkUrl100", "")
                        val art1000 = if (rawArtUrl.isNotBlank()) companionUpgradeArtworkUrl(rawArtUrl) else null
                        val releaseDate = item.optString("releaseDate", "")
                        val year = if (releaseDate.length >= 4) releaseDate.substring(0, 4) else "2026"
                        out.add(
                            SearchCandidate(
                                title = item.optString("trackName", "").trim(),
                                artist = item.optString("artistName", "").trim(),
                                album = item.optString("collectionName", "").trim(),
                                year = year,
                                coverUrl = art1000,
                                previewAudioUrl = item.optString("previewUrl", "").takeIf { it.isNotBlank() }
                            )
                        )
                    }
                    out
                } finally {
                    conn.disconnect()
                }
            }.getOrDefault(emptyList())
        }
    }
}
