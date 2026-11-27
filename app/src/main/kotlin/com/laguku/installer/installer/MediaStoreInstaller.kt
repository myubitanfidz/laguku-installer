package com.laguku.installer.installer

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.laguku.installer.model.AudioFormat
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

enum class DuplicatePolicy {
    REPLACE_OR_UPGRADE,
    KEEP_BOTH
}

data class InstalledMediaResult(
    val audioUri: Uri,
    val audioFileName: String,
    val lrcFileName: String,
    val ttmlFileName: String? = null
)

/**
 * Installs tagged audio files and identically named `.lrc` sidecars into
 * public `Music/Laguku/` via `MediaStore` (`IS_PENDING`), triggers `MediaScannerConnection`,
 * and cleans up all temporary files in `cacheDir` inside a `finally` block.
 */
object MediaStoreInstaller {

    const val RELATIVE_SUBDIR = "Laguku"
    const val LAGUKU_PLAYER_PACKAGE = "com.laguku.player"
    const val ACTION_TRACK_INSTALLED = "com.laguku.player.ACTION_TRACK_INSTALLED"
    const val EXTRA_AUDIO_URI = "extra_audio_uri"
    const val EXTRA_TTML_URI = "extra_ttml_uri"
    const val EXTRA_LRC_URI = "extra_lrc_uri"
    const val EXTRA_TITLE = "extra_title"
    const val EXTRA_ARTIST = "extra_artist"
    private val RELATIVE_MUSIC_PATH = "${Environment.DIRECTORY_MUSIC}/$RELATIVE_SUBDIR"

    fun install(
        context: Context,
        tempAudioFile: File,
        baseFileName: String,
        format: AudioFormat,
        lrcContent: String,
        title: String,
        artist: String,
        album: String,
        ttmlContent: String? = null,
        duplicatePolicy: DuplicatePolicy = DuplicatePolicy.REPLACE_OR_UPGRADE,
        extraTempFiles: List<File> = emptyList(),
        taskId: String? = null
    ): InstalledMediaResult {
        val resolver = context.contentResolver
        val safeBase = sanitizeFileName(baseFileName).ifEmpty { "laguku_track_${System.currentTimeMillis()}" }
        val audioFileName = "$safeBase.${format.extension}"
        val lrcFileName = "$safeBase.lrc"
        val ttmlFileName = if (!ttmlContent.isNullOrBlank()) "$safeBase.ttml" else null

        var insertedAudioUri: Uri? = null
        var insertedLrcUri: Uri? = null
        var insertedTtmlUri: Uri? = null

        try {
            require(tempAudioFile.exists() && tempAudioFile.length() > 0L) {
                "Temporary audio file is missing or empty: ${tempAudioFile.absolutePath}"
            }

            if (duplicatePolicy == DuplicatePolicy.REPLACE_OR_UPGRADE) {
                deleteExistingTrackAndSidecars(context, safeBase)
            }

            val audioValues = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, audioFileName)
                put(MediaStore.Audio.Media.MIME_TYPE, format.mimeType)
                put(MediaStore.Audio.Media.TITLE, title)
                put(MediaStore.Audio.Media.ARTIST, artist)
                put(MediaStore.Audio.Media.ALBUM, album)
                put(MediaStore.Audio.Media.IS_MUSIC, 1)
                put(MediaStore.Audio.Media.RELATIVE_PATH, RELATIVE_MUSIC_PATH)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }

            val audioUri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, audioValues)
                ?: throw IOException("Failed to create MediaStore audio entry for $audioFileName")
            insertedAudioUri = audioUri

            resolver.openOutputStream(audioUri)?.use { out ->
                tempAudioFile.inputStream().use { input ->
                    input.copyTo(out)
                }
            } ?: throw IOException("Failed to open output stream for $audioUri")

            val publishAudio = ContentValues().apply {
                put(MediaStore.Audio.Media.IS_PENDING, 0)
            }
            resolver.update(audioUri, publishAudio, null, null)

            if (lrcContent.isNotBlank()) {
                insertedLrcUri = writeSidecarFile(
                    resolver = resolver,
                    displayName = lrcFileName,
                    mimeType = "application/lrc",
                    content = lrcContent
                )
            }

            if (!ttmlContent.isNullOrBlank() && ttmlFileName != null) {
                insertedTtmlUri = writeSidecarFile(
                    resolver = resolver,
                    displayName = ttmlFileName,
                    mimeType = "application/ttml+xml",
                    content = ttmlContent
                )
            }

            val scannedPaths = buildList {
                resolveMediaPath(context, audioUri)?.let { add(it) }
                insertedLrcUri?.let { resolveMediaPath(context, it)?.let { path -> add(path) } }
                insertedTtmlUri?.let { resolveMediaPath(context, it)?.let { path -> add(path) } }
                if (isEmpty()) {
                    val publicDir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                        RELATIVE_SUBDIR
                    )
                    add(File(publicDir, audioFileName).absolutePath)
                    add(File(publicDir, lrcFileName).absolutePath)
                    if (ttmlFileName != null) add(File(publicDir, ttmlFileName).absolutePath)
                }
            }.toTypedArray()

            MediaScannerConnection.scanFile(context.applicationContext, scannedPaths, null, null)
            broadcastTrackInstalled(
                context = context.applicationContext,
                audioUri = audioUri,
                lrcUri = insertedLrcUri,
                ttmlUri = insertedTtmlUri,
                title = title,
                artist = artist
            )

            return InstalledMediaResult(
                audioUri = audioUri,
                audioFileName = audioFileName,
                lrcFileName = lrcFileName,
                ttmlFileName = ttmlFileName
            )
        } catch (t: Throwable) {
            insertedAudioUri?.let { runCatching { resolver.delete(it, null, null) } }
            insertedLrcUri?.let { runCatching { resolver.delete(it, null, null) } }
            insertedTtmlUri?.let { runCatching { resolver.delete(it, null, null) } }
            throw t
        } finally {
            cleanupTempFiles(context.cacheDir, listOf(tempAudioFile) + extraTempFiles, taskId)
        }
    }

    private fun writeSidecarFile(
        resolver: android.content.ContentResolver,
        displayName: String,
        mimeType: String,
        content: String
    ): Uri? {
        val filesCollection = MediaStore.Files.getContentUri("external")
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_MUSIC_PATH)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(filesCollection, values) ?: return null
        resolver.openOutputStream(uri)?.use { out ->
            out.write(content.toByteArray(StandardCharsets.UTF_8))
        }
        val publish = ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }
        resolver.update(uri, publish, null, null)
        return uri
    }

    /**
     * Deletes any existing audio track (across all supported extensions) and `.lrc`/`.ttml`
     * sidecars sharing [safeBase] inside `Music/Laguku/` so upgrades never create `(1)` duplicates.
     */
    internal fun deleteExistingTrackAndSidecars(context: Context, safeBase: String) {
        val resolver = context.contentResolver
        val audioExts = AudioFormat.entries.map { ".${it.extension}" }.toSet()
        val targetSidecars = setOf("$safeBase.lrc".lowercase(), "$safeBase.ttml".lowercase())

        runCatching {
            val audioCollection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            val projection = arrayOf(
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.DISPLAY_NAME
            )
            val selection = "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?"
            val args = arrayOf("$RELATIVE_MUSIC_PATH%")
            resolver.query(audioCollection, projection, selection, args, null)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol).orEmpty().lowercase()
                    val matchesAudio = audioExts.any { ext -> name == "${safeBase.lowercase()}$ext" }
                    if (matchesAudio) {
                        val uri = ContentUris.withAppendedId(audioCollection, cursor.getLong(idCol))
                        resolver.delete(uri, null, null)
                    }
                }
            }
        }

        runCatching {
            val filesCollection = MediaStore.Files.getContentUri("external")
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME
            )
            val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            val args = arrayOf("$RELATIVE_MUSIC_PATH%")
            resolver.query(filesCollection, projection, selection, args, null)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol).orEmpty().lowercase()
                    if (name in targetSidecars) {
                        val uri = ContentUris.withAppendedId(filesCollection, cursor.getLong(idCol))
                        resolver.delete(uri, null, null)
                    }
                }
            }
        }
    }

    internal fun cleanupTempFiles(cacheDir: File, explicitFiles: List<File>, taskId: String? = null) {
        for (file in explicitFiles) {
            runCatching {
                if (file.exists()) file.delete()
            }
        }
        val prefix = if (!taskId.isNullOrBlank()) "laguku_tmp_${taskId}" else "laguku_tmp_"
        runCatching {
            cacheDir.listFiles()?.forEach { entry ->
                if (entry.isFile && entry.name.startsWith(prefix)) {
                    entry.delete()
                }
            }
        }
    }

    private fun resolveMediaPath(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DATA),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun broadcastTrackInstalled(
        context: Context,
        audioUri: Uri,
        lrcUri: Uri?,
        ttmlUri: Uri?,
        title: String,
        artist: String
    ) {
        val intent = Intent(ACTION_TRACK_INSTALLED).apply {
            setPackage(LAGUKU_PLAYER_PACKAGE)
            setData(audioUri)
            putExtra(EXTRA_AUDIO_URI, audioUri.toString())
            lrcUri?.let { putExtra(EXTRA_LRC_URI, it.toString()) }
            ttmlUri?.let { putExtra(EXTRA_TTML_URI, it.toString()) }
            putExtra(EXTRA_TITLE, title)
            putExtra(EXTRA_ARTIST, artist)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { context.sendBroadcast(intent) }
    }

    internal fun sanitizeFileName(raw: String): String {
        return raw.replace(Regex("""[\\/:*?"<>|]"""), "_")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(120)
    }
}
