package com.example.audio

import android.media.AudioAttributes
import android.media.MediaPlayer
import com.example.data.AudioTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class PlaybackState(
    val activeTrack: AudioTrack? = null,
    val isPlaying: Boolean = false,
    val isLoadingAudio: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val errorMessage: String? = null
)

class AudioPlayerController(private val scope: CoroutineScope) {

    private var mediaPlayer: MediaPlayer? = null
    private var tickerJob: Job? = null
    private var loadJob: Job? = null

    private val _playbackState = MutableStateFlow(PlaybackState())
    val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    fun playOrToggle(track: AudioTrack, resolveFile: suspend () -> Result<File>) {
        val current = _playbackState.value
        if (current.activeTrack?.id == track.id && mediaPlayer != null && !current.isLoadingAudio) {
            togglePlayPause()
            return
        }

        loadJob?.cancel()
        loadJob = scope.launch {
            stopInternal(clearActiveTrack = false)
            _playbackState.value = PlaybackState(
                activeTrack = track,
                isPlaying = false,
                isLoadingAudio = true,
                positionMs = 0L,
                durationMs = track.durationMs,
                errorMessage = null
            )

            val fileResult = resolveFile()
            fileResult.fold(
                onSuccess = { file ->
                    try {
                        val player = withContext(Dispatchers.Main) {
                            MediaPlayer().apply {
                                setAudioAttributes(
                                    AudioAttributes.Builder()
                                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                        .setUsage(AudioAttributes.USAGE_MEDIA)
                                        .build()
                                )
                                setDataSource(file.absolutePath)
                                prepare()
                            }
                        }
                        mediaPlayer = player
                        val duration = player.duration.toLong().coerceAtLeast(track.durationMs)
                        player.setOnCompletionListener {
                            tickerJob?.cancel()
                            _playbackState.value = _playbackState.value.copy(
                                isPlaying = false,
                                positionMs = 0L
                            )
                        }
                        player.start()
                        _playbackState.value = PlaybackState(
                            activeTrack = track,
                            isPlaying = true,
                            isLoadingAudio = false,
                            positionMs = 0L,
                            durationMs = duration,
                            errorMessage = null
                        )
                        startTicker()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        _playbackState.value = _playbackState.value.copy(
                            isPlaying = false,
                            isLoadingAudio = false,
                            errorMessage = e.localizedMessage ?: "Unable to play this audio format."
                        )
                    }
                },
                onFailure = { error ->
                    _playbackState.value = _playbackState.value.copy(
                        isPlaying = false,
                        isLoadingAudio = false,
                        errorMessage = error.localizedMessage ?: "Could not load audio file."
                    )
                }
            )
        }
    }

    fun togglePlayPause() {
        val player = mediaPlayer ?: return
        if (player.isPlaying) {
            player.pause()
            tickerJob?.cancel()
            _playbackState.value = _playbackState.value.copy(
                isPlaying = false,
                positionMs = player.currentPosition.toLong()
            )
        } else {
            player.start()
            _playbackState.value = _playbackState.value.copy(isPlaying = true, errorMessage = null)
            startTicker()
        }
    }

    fun seekTo(positionMs: Long) {
        val player = mediaPlayer ?: return
        val clamped = positionMs.toInt().coerceIn(0, player.duration.coerceAtLeast(0))
        player.seekTo(clamped)
        _playbackState.value = _playbackState.value.copy(positionMs = clamped.toLong())
    }

    fun stopIfTrackDeleted(trackId: String) {
        if (_playbackState.value.activeTrack?.id == trackId) {
            loadJob?.cancel()
            stopInternal(clearActiveTrack = true)
        }
    }

    fun clearError() {
        _playbackState.value = _playbackState.value.copy(errorMessage = null)
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                val player = mediaPlayer
                if (player != null && player.isPlaying) {
                    _playbackState.value = _playbackState.value.copy(
                        positionMs = player.currentPosition.toLong(),
                        durationMs = player.duration.toLong().coerceAtLeast(_playbackState.value.durationMs)
                    )
                }
                delay(250L)
            }
        }
    }

    private fun stopInternal(clearActiveTrack: Boolean) {
        tickerJob?.cancel()
        tickerJob = null
        mediaPlayer?.let { player ->
            try {
                if (player.isPlaying) player.stop()
            } catch (_: Exception) {
            }
            try {
                player.release()
            } catch (_: Exception) {
            }
        }
        mediaPlayer = null
        if (clearActiveTrack) {
            _playbackState.value = PlaybackState()
        }
    }

    fun release() {
        loadJob?.cancel()
        stopInternal(clearActiveTrack = true)
    }
}
