package com.example.data

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

enum class TrackCategory(val label: String) {
    Music("Music"),
    Beats("Beats"),
    Voice("Voice"),
    Podcast("Podcast"),
    Other("Other");

    companion object {
        fun fromRaw(raw: String?): TrackCategory =
            entries.firstOrNull { it.label.equals(raw, ignoreCase = true) } ?: Music
    }
}

enum class StorageMode(val rawValue: String) {
    CLOUD_CHUNKS("CLOUD_CHUNKS"),
    METADATA_LOCAL_CACHE("METADATA_LOCAL_CACHE");

    companion object {
        fun fromRaw(raw: String?): StorageMode =
            entries.firstOrNull { it.rawValue == raw } ?: METADATA_LOCAL_CACHE
    }
}

@Keep
@IgnoreExtraProperties
data class AudioTrack(
    @DocumentId val id: String = "",
    val userId: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val fileName: String = "",
    val mimeType: String = "audio/mpeg",
    val category: String = TrackCategory.Music.label,
    val durationMs: Long = 0L,
    val sizeBytes: Long = 0L,
    val chunkCount: Long = 0L,
    val storageMode: String = StorageMode.METADATA_LOCAL_CACHE.rawValue,
    val favorite: Boolean = false,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    val resolvedCategory: TrackCategory
        get() = TrackCategory.fromRaw(category)

    val resolvedStorageMode: StorageMode
        get() = StorageMode.fromRaw(storageMode)
}
