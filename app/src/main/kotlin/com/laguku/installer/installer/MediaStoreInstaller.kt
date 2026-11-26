package com.laguku.installer.installer

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.laguku.installer.model.AudioFormat
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

data class InstalledMediaResult(
    val audioUri: Uri,
    val audioFileName: String,
    val lrcFileName: String
)

/**
 * Installs tagged audio files and identically named `.lrc` sidecars into
 * public `Music/Laguku/` via `MediaStore` (`IS_PENDING`), triggers `MediaScannerConnection`,
 * and cleans up all temporary files in `cacheDir` inside a `finally` block.
 */
object MediaStoreInstaller {

    const val RELATIVE_SUBDIR = "Laguku"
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
        extraTempFiles: List<File> = emptyList()
    ): InstalledMediaResult {
        val resolver = context.contentResolver
        val safeBase = sanitizeFileName(baseFileName).ifEmpty { "laguku_track_${System.currentTimeMillis()}" }
        val audioFileName = "$safeBase.${format.extension}"
        val lrcFileName = "$safeBase.lrc"

        var insertedAudioUri: Uri? = null
        var insertedLrcUri: Uri? = null

        try {
            require(tempAudioFile.exists() && tempAudioFile.length() > 0L) {
                "Temporary audio file is missing or empty: ${tempAudioFile.absolutePath}"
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
                val filesCollection = MediaStore.Files.getContentUri("external")
                val lrcValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, lrcFileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/lrc")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_MUSIC_PATH)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }

                val lrcUri = resolver.insert(filesCollection, lrcValues)
                if (lrcUri != null) {
                    insertedLrcUri = lrcUri
                    resolver.openOutputStream(lrcUri)?.use { out ->
                        out.write(lrcContent.toByteArray(StandardCharsets.UTF_8))
                    }
                    val publishLrc = ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    resolver.update(lrcUri, publishLrc, null, null)
                }
            }

            val scannedPaths = buildList {
                resolveMediaPath(context, audioUri)?.let { add(it) }
                insertedLrcUri?.let { resolveMediaPath(context, it)?.let { path -> add(path) } }
                if (isEmpty()) {
                    val publicDir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                        RELATIVE_SUBDIR
                    )
                    add(File(publicDir, audioFileName).absolutePath)
                    add(File(publicDir, lrcFileName).absolutePath)
                }
            }.toTypedArray()

            MediaScannerConnection.scanFile(context.applicationContext, scannedPaths, null, null)

            return InstalledMediaResult(
                audioUri = audioUri,
                audioFileName = audioFileName,
                lrcFileName = lrcFileName
            )
        } catch (t: Throwable) {
            insertedAudioUri?.let { runCatching { resolver.delete(it, null, null) } }
            insertedLrcUri?.let { runCatching { resolver.delete(it, null, null) } }
            throw t
        } finally {
            cleanupTempFiles(context.cacheDir, listOf(tempAudioFile) + extraTempFiles)
        }
    }

    internal fun cleanupTempFiles(cacheDir: File, explicitFiles: List<File>) {
        for (file in explicitFiles) {
            runCatching {
                if (file.exists()) file.delete()
            }
        }
        runCatching {
            cacheDir.listFiles()?.forEach { entry ->
                if (entry.isFile && entry.name.startsWith("laguku_tmp_")) {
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

    internal fun sanitizeFileName(raw: String): String {
        return raw.replace(Regex("""[\\/:*?"<>|]"""), "_")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(120)
    }
}
