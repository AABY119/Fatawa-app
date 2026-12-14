package com.example.data

import android.content.Context
import com.example.R
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.Blob
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

class AudioRepository(
    private val db: FirebaseFirestore,
    private val audioCacheDir: File,
    private val auth: FirebaseAuth = Firebase.auth
) {
    constructor(context: Context) : this(
        db = FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        ),
        audioCacheDir = File(context.applicationContext.filesDir, "audio_cache").apply { mkdirs() }
    )

    companion object {
        const val CHUNK_SIZE_BYTES = 512 * 1024 // 512 KB per Firestore chunk (< 768 KB rule limit)
        const val MAX_CLOUD_CHUNKS = 20 // Up to 10 MB stored directly as Firestore Blob chunks
        const val MAX_CLOUD_BYTES = CHUNK_SIZE_BYTES.toLong() * MAX_CLOUD_CHUNKS
    }

    private fun requireUserId(): String =
        auth.currentUser?.uid
            ?: throw IllegalStateException("Please sign in with Google before accessing SoundVault.")

    fun observeTracks(userId: String): Flow<List<AudioTrack>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Signed-in user mismatch; refusing cross-user query." }
        val path = "users/$uid/tracks"
        emitAll(
            db.collection("users").document(uid).collection("tracks")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        AudioTrack::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).sortedByDescending { it.createdAt?.toDate()?.time ?: 0L }
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    suspend fun uploadAudioToFirebase(
        userId: String,
        staged: StagedAudioFile,
        onProgress: (uploadedChunks: Int, totalChunks: Int) -> Unit
    ): Result<AudioTrack> = withContext(Dispatchers.IO) {
        var docPath = "users/$userId/tracks"
        val uid = try {
            requireUserId()
        } catch (e: Exception) {
            staged.stagedFile.delete()
            return@withContext Result.failure(e)
        }

        if (uid != userId) {
            staged.stagedFile.delete()
            return@withContext Result.failure(IllegalStateException("Signed-in user changed during upload."))
        }

        val tracksCollection = db.collection("users").document(uid).collection("tracks")
        val trackDocRef = tracksCollection.document()
        val trackId = trackDocRef.id
        docPath = trackDocRef.path

        val finalCacheFile = File(audioCacheDir, "$trackId.audio")

        return@withContext try {
            audioCacheDir.mkdirs()
            if (!staged.stagedFile.renameTo(finalCacheFile)) {
                staged.stagedFile.copyTo(finalCacheFile, overwrite = true)
                staged.stagedFile.delete()
            }

            val sanitizedTitle = staged.title.trim().ifBlank { "Untitled Audio" }.take(120)
            val sanitizedArtist = staged.artist.trim().ifBlank { "Unknown Artist" }.take(100)
            val sanitizedAlbum = staged.album.trim().take(100)
            val sanitizedFileName = staged.fileName.trim().ifBlank { "audio_track" }.take(180)
            val sanitizedMime = staged.mimeType.trim().ifBlank { "audio/mpeg" }.take(80)
            val clampedDuration = staged.durationMs.coerceIn(0L, 86_400_000L)
            val clampedSize = staged.sizeBytes.coerceIn(1L, 1_073_741_824L)

            val initialPayload = mapOf(
                "userId" to uid,
                "title" to sanitizedTitle,
                "artist" to sanitizedArtist,
                "album" to sanitizedAlbum,
                "fileName" to sanitizedFileName,
                "mimeType" to sanitizedMime,
                "category" to staged.suggestedCategory.label,
                "durationMs" to clampedDuration,
                "sizeBytes" to clampedSize,
                "chunkCount" to 0L,
                "storageMode" to StorageMode.METADATA_LOCAL_CACHE.rawValue,
                "favorite" to false,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )

            trackDocRef.set(initialPayload).await()

            var uploadedChunkCount = 0L
            var finalStorageMode = StorageMode.METADATA_LOCAL_CACHE

            if (clampedSize <= MAX_CLOUD_BYTES) {
                val totalChunks = ((clampedSize + CHUNK_SIZE_BYTES - 1L) / CHUNK_SIZE_BYTES).toInt()
                    .coerceIn(1, MAX_CLOUD_CHUNKS)
                onProgress(0, totalChunks)

                val buffer = ByteArray(CHUNK_SIZE_BYTES)
                FileInputStream(finalCacheFile).use { fis ->
                    for (index in 0 until totalChunks) {
                        var totalRead = 0
                        while (totalRead < CHUNK_SIZE_BYTES) {
                            val read = fis.read(buffer, totalRead, CHUNK_SIZE_BYTES - totalRead)
                            if (read <= 0) break
                            totalRead += read
                        }
                        if (totalRead > 0) {
                            val slice = if (totalRead == buffer.size) buffer else buffer.copyOf(totalRead)
                            val chunkId = "chunk_${index.toString().padStart(3, '0')}"
                            val chunkRef = trackDocRef.collection("chunks").document(chunkId)
                            docPath = chunkRef.path
                            val chunkPayload = mapOf(
                                "userId" to uid,
                                "trackId" to trackId,
                                "chunkIndex" to index.toLong(),
                                "data" to Blob.fromBytes(slice),
                                "createdAt" to FieldValue.serverTimestamp()
                            )
                            chunkRef.set(chunkPayload).await()
                            uploadedChunkCount++
                            onProgress(index + 1, totalChunks)
                        }
                    }
                }

                docPath = trackDocRef.path
                trackDocRef.update(
                    mapOf(
                        "chunkCount" to uploadedChunkCount,
                        "storageMode" to StorageMode.CLOUD_CHUNKS.rawValue,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
                finalStorageMode = StorageMode.CLOUD_CHUNKS
            } else {
                onProgress(1, 1)
            }

            Result.success(
                AudioTrack(
                    id = trackId,
                    userId = uid,
                    title = sanitizedTitle,
                    artist = sanitizedArtist,
                    album = sanitizedAlbum,
                    fileName = sanitizedFileName,
                    mimeType = sanitizedMime,
                    category = staged.suggestedCategory.label,
                    durationMs = clampedDuration,
                    sizeBytes = clampedSize,
                    chunkCount = uploadedChunkCount,
                    storageMode = finalStorageMode.rawValue,
                    favorite = false
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun ensurePlayableAudioFile(userId: String, track: AudioTrack): Result<File> =
        withContext(Dispatchers.IO) {
            val localFile = File(audioCacheDir, "${track.id}.audio")
            if (localFile.exists() && localFile.length() > 0L) {
                return@withContext Result.success(localFile)
            }

            if (track.resolvedStorageMode != StorageMode.CLOUD_CHUNKS || track.chunkCount <= 0L) {
                return@withContext Result.failure(
                    IllegalStateException("This large track (>10 MB) was cached locally on its original upload device.")
                )
            }

            val chunksPath = "users/$userId/tracks/${track.id}/chunks"
            return@withContext try {
                val uid = requireUserId()
                check(uid == userId) { "Signed-in user mismatch." }
                val snapshot = db.collection("users").document(uid)
                    .collection("tracks").document(track.id)
                    .collection("chunks")
                    .orderBy("chunkIndex")
                    .get()
                    .await()

                if (snapshot.isEmpty) {
                    return@withContext Result.failure(IllegalStateException("No audio chunks found in Firebase."))
                }

                audioCacheDir.mkdirs()
                val tempDownload = File(audioCacheDir, "${track.id}.download")
                FileOutputStream(tempDownload).use { fos ->
                    for (doc in snapshot.documents) {
                        val blob = doc.getBlob("data")
                            ?: throw IllegalStateException("Corrupt audio chunk ${doc.id}.")
                        fos.write(blob.toBytes())
                    }
                }
                if (!tempDownload.renameTo(localFile)) {
                    tempDownload.copyTo(localFile, overwrite = true)
                    tempDownload.delete()
                }
                Result.success(localFile)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFirestoreError(e, OperationType.LIST, chunksPath)
                Result.failure(e)
            }
        }

    suspend fun updateTrackMetadata(
        userId: String,
        trackId: String,
        title: String,
        artist: String,
        album: String,
        category: TrackCategory
    ): Result<Unit> {
        val docPath = "users/$userId/tracks/$trackId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Signed-in user mismatch." }
            require(trackId.isNotBlank()) { "Track ID must not be blank." }
            val cleanTitle = title.trim().take(120)
            val cleanArtist = artist.trim().take(100)
            val cleanAlbum = album.trim().take(100)
            require(cleanTitle.isNotEmpty()) { "Title cannot be empty." }
            require(cleanArtist.isNotEmpty()) { "Artist cannot be empty." }

            db.collection("users").document(uid)
                .collection("tracks").document(trackId)
                .update(
                    mapOf(
                        "title" to cleanTitle,
                        "artist" to cleanArtist,
                        "album" to cleanAlbum,
                        "category" to category.label,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun toggleFavorite(
        userId: String,
        trackId: String,
        favorite: Boolean
    ): Result<Unit> {
        val docPath = "users/$userId/tracks/$trackId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Signed-in user mismatch." }
            require(trackId.isNotBlank()) { "Track ID must not be blank." }
            db.collection("users").document(uid)
                .collection("tracks").document(trackId)
                .update(
                    mapOf(
                        "favorite" to favorite,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteTrack(userId: String, trackId: String): Result<Unit> {
        val docPath = "users/$userId/tracks/$trackId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Signed-in user mismatch." }
            require(trackId.isNotBlank()) { "Track ID must not be blank." }

            val trackRef = db.collection("users").document(uid).collection("tracks").document(trackId)
            val chunksSnapshot = trackRef.collection("chunks").get().await()
            if (!chunksSnapshot.isEmpty) {
                val batch = db.batch()
                for (chunkDoc in chunksSnapshot.documents) {
                    batch.delete(chunkDoc.reference)
                }
                batch.commit().await()
            }
            trackRef.delete().await()

            File(audioCacheDir, "$trackId.audio").delete()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }
}
