package com.player.streameraudio.presentation.playback

import android.content.ComponentName
import android.content.Context
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionToken
import com.player.streameraudio.data.repository.SavedChannelStatus
import com.player.streameraudio.service.PlaybackService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.guava.await
import javax.inject.Inject
import javax.inject.Singleton

data class PlaybackSnapshot(
    val connected: Boolean = false,
    val mediaItem: MediaItem? = null,
    val isPlaying: Boolean = false,
    val playbackState: Int = Player.STATE_IDLE,
    val errorMessage: String? = null,
    val isResolving: Boolean = false
)

@Singleton
class PlaybackConnection @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val _snapshot = MutableStateFlow(PlaybackSnapshot())
    val snapshot: StateFlow<PlaybackSnapshot> = _snapshot
    private var browser: MediaBrowser? = null
    private var connecting = false
    private var requestedItem: MediaItem? = null
    private var requestError: String? = null

    private val browserListener = object : MediaBrowser.Listener {
        @OptIn(UnstableApi::class)
        override fun onError(controller: MediaController, sessionError: SessionError) {
            val failedId = sessionError.extras.getString(MediaConstants.EXTRA_KEY_MEDIA_ID)
            val selectedId = (requestedItem ?: controller.currentMediaItem)?.mediaId
            if (failedId != null && failedId != selectedId) return

            requestError = sessionError.message
            publish()
        }
    }

    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = publish()
        override fun onIsPlayingChanged(isPlaying: Boolean) = publish()
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY && browser?.currentMediaItem?.mediaId == requestedItem?.mediaId) {
                requestedItem = null
                requestError = null
            }
            publish()
        }
        override fun onPlayerError(error: PlaybackException) {
            _snapshot.value = _snapshot.value.copy(
                errorMessage = error.localizedMessage ?: "Playback failed",
                isResolving = false
            )
        }
    }

    fun connect() {
        if (browser != null || connecting) return
        connecting = true
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaBrowser.Builder(context, token).setListener(browserListener).buildAsync()
        future.addListener({
            runCatching { future.get() }.onSuccess {
                browser = it
                connecting = false
                it.addListener(listener)
                publish()
            }.onFailure {
                connecting = false
                _snapshot.value = PlaybackSnapshot(errorMessage = it.localizedMessage)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    @OptIn(UnstableApi::class)
    suspend fun children(parentId: String, page: Int = 0, pageSize: Int = 50): List<MediaItem> {
        var active = browser
        if (active == null) {
            connect()
            kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                while (browser == null) {
                kotlinx.coroutines.delay(50)
                }
            }
            active = browser
        }
        val result = (active ?: error("Playback service is unavailable"))
            .getChildren(parentId, page, pageSize, null).await()
        check(result.resultCode == androidx.media3.session.SessionResult.RESULT_SUCCESS) {
            result.sessionError?.message ?: "Unable to load media library (code ${result.resultCode})"
        }
        return result.value.orEmpty()
    }

    suspend fun search(query: String, pageSize: Int = 50): List<MediaItem> {
        var active = browser
        if (active == null) {
            connect()
            kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                while (browser == null) kotlinx.coroutines.delay(50)
            }
            active = browser
        }
        val connected = active ?: error("Playback service is unavailable")
        val searchResult = connected.search(query, null).await()
        check(searchResult.resultCode == androidx.media3.session.SessionResult.RESULT_SUCCESS) {
            "Unable to start search (code ${searchResult.resultCode})"
        }
        val result = connected.getSearchResult(query, 0, pageSize, null).await()
        check(result.resultCode == androidx.media3.session.SessionResult.RESULT_SUCCESS) {
            "Unable to load search results (code ${result.resultCode})"
        }
        return result.value.orEmpty()
    }

    fun play(item: MediaItem): Boolean {
        if (SavedChannelStatus.from(item) == SavedChannelStatus.OFFLINE) return false
        val active = browser?.takeIf { it.isConnected && it.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS) }
            ?: return false
        val source = item.mediaMetadata
        val playbackItem = MediaItem.Builder()
            .setMediaId(item.mediaId)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(source.title)
                    .setArtist(source.artist)
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                    .setExtras(source.extras)
                    .build()
            )
            .build()
        requestedItem = playbackItem
        requestError = null
        _snapshot.value = _snapshot.value.copy(
            mediaItem = playbackItem,
            isPlaying = false,
            playbackState = Player.STATE_IDLE,
            errorMessage = null,
            isResolving = true
        )
        active.setMediaItem(playbackItem)
        active.prepare()
        active.play()
        return true
    }

    fun togglePlayback() { browser?.let { if (it.isPlaying) it.pause() else it.play() } }
    fun stop() {
        requestedItem = null
        requestError = null
        browser?.apply { stop(); clearMediaItems() }
        publish()
    }

    fun retry() {
        val item = requestedItem ?: browser?.currentMediaItem ?: return
        play(item)
    }

    fun setSleepTimer(minutes: Int?) {
        val action = if (minutes == null) PlaybackService.COMMAND_CANCEL_SLEEP_TIMER else PlaybackService.COMMAND_SET_SLEEP_TIMER
        val args = android.os.Bundle().apply { if (minutes != null) putLong("duration_ms", minutes * 60_000L) }
        browser?.sendCustomCommand(SessionCommand(action, android.os.Bundle.EMPTY), args)
    }

    private fun publish() {
        val active = browser
        val currentItem = active?.currentMediaItem ?: requestedItem
        val playbackState = active?.playbackState ?: Player.STATE_IDLE
        val error = requestError ?: active?.playerError?.localizedMessage
        val resolving = error == null && currentItem != null && when (playbackState) {
            Player.STATE_READY, Player.STATE_ENDED -> false
            else -> _snapshot.value.isResolving
        }
        _snapshot.value = PlaybackSnapshot(
            connected = active != null && active.isConnected,
            mediaItem = currentItem,
            isPlaying = active?.isPlaying == true,
            playbackState = playbackState,
            errorMessage = error,
            isResolving = resolving
        )
    }
}
