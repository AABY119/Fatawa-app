package com.example.data

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

data class StagedAudioFile(
    val stagedFile: File,
    val title: String,
    val artist: String,
    val album: String,
    val fileName: String,
    val mimeType: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val suggestedCategory: TrackCategory
)

object AudioMetadataExtractor {

    fun stageAndExtract(context: Context, uri: Uri): StagedAudioFile {
        val resolver = context.contentResolver
        var displayName = "audio_track_${System.currentTimeMillis()}.mp3"
        var queriedSize = -1L

        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        val nameVal = cursor.getString(nameIdx)
                        if (!nameVal.isNullOrBlank()) displayName = nameVal
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        queriedSize = cursor.getLong(sizeIdx)
                    }
                }
            }

        val mimeType = resolver.getType(uri)?.takeIf { it.isNotBlank() } ?: "audio/mpeg"

        val cacheRoot = File(context.filesDir, "audio_cache").apply { mkdirs() }
        val tempFile = File(cacheRoot, "staging_${UUID.randomUUID()}.audio")

        val copiedBytes = resolver.openInputStream(uri)?.use { input ->
            FileOutputStream(tempFile).use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        } ?: throw IllegalStateException("Unable to read the selected audio file.")

        val actualSize = if (copiedBytes > 0L) copiedBytes else queriedSize
        if (actualSize <= 0L) {
            tempFile.delete()
            throw IllegalArgumentException("The selected audio file appears to be empty.")
        }

        var metaTitle: String? = null
        var metaArtist: String? = null
        var metaAlbum: String? = null
        var durationMs = 0L

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(tempFile.absolutePath)
            metaTitle = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
            metaArtist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
            metaAlbum = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.coerceIn(0L, 86_400_000L) ?: 0L
        } catch (_: Exception) {
            // Non-fatal: fallback to file name when embedded ID3 tags are absent
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }

        val fallbackTitle = displayName
            .substringBeforeLast('.')
            .replace('_', ' ')
            .replace('-', ' ')
            .trim()
            .ifBlank { "Untitled Audio" }

        val cleanTitle = (metaTitle?.trim()?.takeIf { it.isNotBlank() } ?: fallbackTitle).take(120)
        val cleanArtist = (metaArtist?.trim()?.takeIf { it.isNotBlank() } ?: "Unknown Artist").take(100)
        val cleanAlbum = (metaAlbum?.trim() ?: "").take(100)
        val cleanFileName = displayName.trim().ifBlank { "audio_track" }.take(180)
        val cleanMime = mimeType.trim().take(80)

        val lowerName = cleanFileName.lowercase()
        val suggestedCategory = when {
            lowerName.contains("voice") || lowerName.contains("memo") || lowerName.contains("rec") -> TrackCategory.Voice
            lowerName.contains("beat") || lowerName.contains("loop") || lowerName.contains("drum") -> TrackCategory.Beats
            lowerName.contains("pod") || durationMs > 15 * 60 * 1000L -> TrackCategory.Podcast
            else -> TrackCategory.Music
        }

        return StagedAudioFile(
            stagedFile = tempFile,
            title = cleanTitle,
            artist = cleanArtist,
            album = cleanAlbum,
            fileName = cleanFileName,
            mimeType = cleanMime,
            durationMs = durationMs,
            sizeBytes = actualSize,
            suggestedCategory = suggestedCategory
        )
    }
}
