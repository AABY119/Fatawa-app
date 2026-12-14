package com.example.ui

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.audio.AudioPlayerController
import com.example.audio.PlaybackState
import com.example.data.AudioMetadataExtractor
import com.example.data.AudioRepository
import com.example.data.AudioTrack
import com.example.data.StorageMode
import com.example.data.TrackCategory
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface TracksUiState {
    data object Loading : TracksUiState
    data class Success(val tracks: List<AudioTrack>) : TracksUiState
    data class Error(val message: String) : TracksUiState
}

sealed interface UploadStatus {
    data object Idle : UploadStatus
    data class Staging(val fileName: String = "Reading audio file…") : UploadStatus
    data class Uploading(
        val fileName: String,
        val sizeBytes: Long,
        val uploadedChunks: Int,
        val totalChunks: Int
    ) : UploadStatus {
        val progress: Float
            get() = if (totalChunks <= 0) 0f else (uploadedChunks.toFloat() / totalChunks).coerceIn(0f, 1f)
    }
}

enum class LibraryFilter(val label: String) {
    All("All"),
    Favorites("Favorites"),
    Music("Music"),
    Beats("Beats"),
    Voice("Voice"),
    Podcast("Podcast"),
    Other("Other")
}

class SoundVaultViewModel(
    private val repository: AudioRepository,
    private val currentUserId: String
) : ViewModel() {

    private val playerController = AudioPlayerController(viewModelScope)
    val playbackState: StateFlow<PlaybackState> = playerController.playbackState

    private val _uploadStatus = MutableStateFlow<UploadStatus>(UploadStatus.Idle)
    val uploadStatus: StateFlow<UploadStatus> = _uploadStatus.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _selectedFilter = MutableStateFlow(LibraryFilter.All)
    val selectedFilter: StateFlow<LibraryFilter> = _selectedFilter.asStateFlow()

    private val _snackbarEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

    private val _editingTrack = MutableStateFlow<AudioTrack?>(null)
    val editingTrack: StateFlow<AudioTrack?> = _editingTrack.asStateFlow()

    private val _deletingTrack = MutableStateFlow<AudioTrack?>(null)
    val deletingTrack: StateFlow<AudioTrack?> = _deletingTrack.asStateFlow()

    private val rawTracksState: StateFlow<TracksUiState> = repository.observeTracks(currentUserId)
        .map<List<AudioTrack>, TracksUiState> { TracksUiState.Success(it) }
        .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            val rootError = firestoreError ?: error
            Log.w(TAG, "Error observing tracks", rootError)
            emit(TracksUiState.Error(rootError.message ?: "Failed to load tracks from Firebase."))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = TracksUiState.Loading
        )

    val allTracksState: StateFlow<TracksUiState> = rawTracksState

    val filteredTracks: StateFlow<List<AudioTrack>> = combine(
        rawTracksState,
        _searchQuery,
        _selectedFilter
    ) { state, query, filter ->
        val list = (state as? TracksUiState.Success)?.tracks.orEmpty()
        val trimmed = query.trim().lowercase()
        list.filter { track ->
            val matchesFilter = when (filter) {
                LibraryFilter.All -> true
                LibraryFilter.Favorites -> track.favorite
                LibraryFilter.Music -> track.resolvedCategory == TrackCategory.Music
                LibraryFilter.Beats -> track.resolvedCategory == TrackCategory.Beats
                LibraryFilter.Voice -> track.resolvedCategory == TrackCategory.Voice
                LibraryFilter.Podcast -> track.resolvedCategory == TrackCategory.Podcast
                LibraryFilter.Other -> track.resolvedCategory == TrackCategory.Other
            }
            val matchesQuery = trimmed.isEmpty() ||
                track.title.lowercase().contains(trimmed) ||
                track.artist.lowercase().contains(trimmed) ||
                track.fileName.lowercase().contains(trimmed)
            matchesFilter && matchesQuery
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
        initialValue = emptyList()
    )

    fun onSearchQueryChanged(query: String) {
        _searchQuery.value = query
    }

    fun onFilterSelected(filter: LibraryFilter) {
        _selectedFilter.value = filter
    }

    fun uploadAudioToFirebase(context: Context, uri: Uri) {
        if (_uploadStatus.value !is UploadStatus.Idle) {
            _snackbarEvents.tryEmit("Please wait for the current upload to finish.")
            return
        }
        val appContext = context.applicationContext
        viewModelScope.launch {
            _uploadStatus.value = UploadStatus.Staging()
            try {
                val staged = withContext(Dispatchers.IO) {
                    AudioMetadataExtractor.stageAndExtract(appContext, uri)
                }
                val totalChunks = if (staged.sizeBytes <= AudioRepository.MAX_CLOUD_BYTES) {
                    ((staged.sizeBytes + AudioRepository.CHUNK_SIZE_BYTES - 1L) / AudioRepository.CHUNK_SIZE_BYTES)
                        .toInt()
                        .coerceIn(1, AudioRepository.MAX_CLOUD_CHUNKS)
                } else {
                    1
                }
                _uploadStatus.value = UploadStatus.Uploading(
                    fileName = staged.title,
                    sizeBytes = staged.sizeBytes,
                    uploadedChunks = 0,
                    totalChunks = totalChunks
                )

                val result = repository.uploadAudioToFirebase(
                    userId = currentUserId,
                    staged = staged,
                    onProgress = { uploaded, total ->
                        _uploadStatus.value = UploadStatus.Uploading(
                            fileName = staged.title,
                            sizeBytes = staged.sizeBytes,
                            uploadedChunks = uploaded,
                            totalChunks = total
                        )
                    }
                )

                result.fold(
                    onSuccess = { uploadedTrack ->
                        val msg = if (uploadedTrack.resolvedStorageMode == StorageMode.CLOUD_CHUNKS) {
                            "Uploaded \"${uploadedTrack.title}\" to Firebase (${uploadedTrack.chunkCount} chunks)"
                        } else {
                            "Saved \"${uploadedTrack.title}\" metadata to Firebase (audio >10 MB cached locally)"
                        }
                        _snackbarEvents.tryEmit(msg)
                    },
                    onFailure = { err ->
                        _snackbarEvents.tryEmit(err.localizedMessage ?: "Upload failed.")
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _snackbarEvents.tryEmit(e.localizedMessage ?: "Could not read selected audio file.")
            } finally {
                _uploadStatus.value = UploadStatus.Idle
            }
        }
    }

    fun playOrToggleTrack(track: AudioTrack) {
        playerController.playOrToggle(track) {
            repository.ensurePlayableAudioFile(currentUserId, track)
        }
    }

    fun toggleCurrentPlayback() {
        playerController.togglePlayPause()
    }

    fun seekTo(positionMs: Long) {
        playerController.seekTo(positionMs)
    }

    fun playNextTrack() {
        val list = filteredTracks.value
        val currentId = playbackState.value.activeTrack?.id ?: return
        val index = list.indexOfFirst { it.id == currentId }
        if (index >= 0 && list.isNotEmpty()) {
            val next = list[(index + 1) % list.size]
            playOrToggleTrack(next)
        }
    }

    fun playPreviousTrack() {
        val list = filteredTracks.value
        val currentId = playbackState.value.activeTrack?.id ?: return
        val index = list.indexOfFirst { it.id == currentId }
        if (index >= 0 && list.isNotEmpty()) {
            val prev = list[if (index == 0) list.lastIndex else index - 1]
            playOrToggleTrack(prev)
        }
    }

    fun toggleFavorite(track: AudioTrack) {
        viewModelScope.launch {
            repository.toggleFavorite(currentUserId, track.id, !track.favorite)
                .onFailure { err ->
                    _snackbarEvents.tryEmit(err.localizedMessage ?: "Could not update favorite.")
                }
        }
    }

    fun openEditDialog(track: AudioTrack) {
        _editingTrack.value = track
    }

    fun dismissEditDialog() {
        _editingTrack.value = null
    }

    fun saveTrackMetadata(
        track: AudioTrack,
        title: String,
        artist: String,
        album: String,
        category: TrackCategory
    ) {
        viewModelScope.launch {
            repository.updateTrackMetadata(
                userId = currentUserId,
                trackId = track.id,
                title = title,
                artist = artist,
                album = album,
                category = category
            ).fold(
                onSuccess = {
                    _editingTrack.value = null
                    _snackbarEvents.tryEmit("Updated track details.")
                },
                onFailure = { err ->
                    _snackbarEvents.tryEmit(err.localizedMessage ?: "Failed to update track.")
                }
            )
        }
    }

    fun requestDeleteTrack(track: AudioTrack) {
        _deletingTrack.value = track
    }

    fun dismissDeleteDialog() {
        _deletingTrack.value = null
    }

    fun confirmDeleteTrack() {
        val target = _deletingTrack.value ?: return
        _deletingTrack.value = null
        playerController.stopIfTrackDeleted(target.id)
        viewModelScope.launch {
            repository.deleteTrack(currentUserId, target.id).fold(
                onSuccess = { _snackbarEvents.tryEmit("Deleted \"${target.title}\".") },
                onFailure = { err -> _snackbarEvents.tryEmit(err.localizedMessage ?: "Delete failed.") }
            )
        }
    }

    fun clearPlaybackError() {
        playerController.clearError()
    }

    override fun onCleared() {
        super.onCleared()
        playerController.release()
    }

    private companion object {
        const val TAG = "SoundVaultVM"
        const val STOP_TIMEOUT_MILLIS = 5000L
    }
}
