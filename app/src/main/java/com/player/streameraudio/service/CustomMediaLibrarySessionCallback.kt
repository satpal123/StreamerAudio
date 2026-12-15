package com.player.streameraudio.service

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.player.streameraudio.data.auth.TokenStore
import com.player.streameraudio.data.network.NetworkMonitor
import com.player.streameraudio.data.playback.StreamResolver
import com.player.streameraudio.data.repository.SavedChannelStatus
import com.player.streameraudio.data.repository.SavedChannelStatusRepository
import com.player.streameraudio.data.settings.LastPlayedStream
import com.player.streameraudio.data.settings.SavedStream
import com.player.streameraudio.data.util.Constants
import com.player.streameraudio.data.util.ResponseState
import com.player.streameraudio.domain.repository.PlaybackSettingsRepository
import com.player.streameraudio.domain.usecase.GetBackendCategoriesUseCase
import com.player.streameraudio.domain.usecase.GetBackendChannelsUseCase
import com.player.streameraudio.domain.usecase.GetBackendProfileImageUseCase
import com.player.streameraudio.domain.usecase.GetBackendTopStreamsUseCase
import com.player.streameraudio.domain.usecase.GetStreamsByGameUseCase
import com.player.streameraudio.domain.usecase.GetTopGamesUseCase
import com.player.streameraudio.domain.usecase.GetTopStreamsUseCase
import com.player.streameraudio.domain.usecase.GetTwitchStreamsDetailsUseCase
import com.player.streameraudio.domain.usecase.GetTwitchStreamsUseCase
import com.player.streameraudio.domain.usecase.GetTwitchUserUseCase
import com.player.streameraudio.domain.usecase.SearchTwitchChannelsUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.future.future
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import dagger.hilt.android.qualifiers.ApplicationContext
import android.util.Log as AndroidLog


@OptIn(UnstableApi::class)
class CustomMediaLibrarySessionCallback @Inject constructor(
    private val twitchUserUseCase: GetTwitchUserUseCase,
    private val twitchStreamsUseCase: GetTwitchStreamsUseCase,
    private val twitchStreamsDetailsUseCase: GetTwitchStreamsDetailsUseCase,
    private val getTopStreamsUseCase: GetTopStreamsUseCase,
    private val getTopGamesUseCase: GetTopGamesUseCase,
    private val getStreamsByGameUseCase: GetStreamsByGameUseCase,
    private val searchTwitchChannelsUseCase: SearchTwitchChannelsUseCase,
    private val getBackendCategoriesUseCase: GetBackendCategoriesUseCase,
    private val getBackendChannelsUseCase: GetBackendChannelsUseCase,
    private val getBackendTopStreamsUseCase: GetBackendTopStreamsUseCase,
    private val getBackendProfileImageUseCase: GetBackendProfileImageUseCase,
    private val tokenStore: TokenStore,
    private val playbackSettingsRepository: PlaybackSettingsRepository,
    private val streamResolver: StreamResolver,
    private val networkMonitor: NetworkMonitor,
    private val savedChannelStatusRepository: SavedChannelStatusRepository,
    @ApplicationContext private val context: Context
) : MediaLibrarySession.Callback {

    private val coroutineScope = CoroutineScope(Dispatchers.Main + Job())
    private var sleepTimerJob: Job? = null
    private val savedFolders = listOf(
        createBrowsableItem(FAVORITES, "Favorites", "Saved channels"),
        createBrowsableItem(RECENTS, "Recently played", "Your listening history")
    )

    // Cache browse metadata by mediaId so Now Playing shows correct values.
    private data class CachedPlayable(
        val title: String,
        val artist: String,
        val artwork: Uri?,      // list artwork (thumbnail)
        val userLogin: String?,
        val startedAtMs: Long?,
        val gameName: String?
    )

    private val playableCache = ConcurrentHashMap<String, CachedPlayable>()

    // Cache streamer avatars by login (used on playback / Now Playing)
    private val avatarCache = ConcurrentHashMap<String, Uri>()

    private suspend fun getAvatarUriUnauth(login: String): Uri? {
        val key = login.trim().lowercase()
        avatarCache[key]?.let { return it }

        // Best-effort so playback doesn't hang on artwork
        val uri = withTimeoutOrNull(2000L) { fetchProfileImageUnauthenticated(key) }
        if (uri != null && uri != Uri.EMPTY) {
            avatarCache[key] = uri
            return uri
        }
        return null
    }

    fun clearCachesForLogout() {
        playableCache.clear()
        avatarCache.clear()
        cursorCache.clear()
    }

    fun commandButtonsForMediaItems(): List<CommandButton> =
        listOf(favoriteButton(isFavorite = false, "Save or remove channel"))

    fun refreshMediaButtons(session: MediaSession) {
        coroutineScope.launch {
            updateMediaButtons(session)
        }
    }

    fun handlePlayerError(session: MediaSession, error: PlaybackException) {
        coroutineScope.launch {
            retryButtonVisible = true
            val offline = !networkMonitor.isOnline()
            val friendlyError = if (offline) {
                offlinePlaybackException()
            } else {
                PlaybackException(
                    "Unable to play this stream. Select Retry.",
                    error,
                    error.errorCode
                )
            }
            session.setPlaybackException(friendlyError)
            updateMediaButtons(session)
        }
    }

    fun clearPlaybackError(session: MediaSession) {
        coroutineScope.launch {
            retryButtonVisible = false
            session.setPlaybackException(null)
            updateMediaButtons(session)
        }
    }

    @Volatile
    private var retryButtonVisible = false

    @OptIn(UnstableApi::class)
    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo
    ): MediaSession.ConnectionResult {
        val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
            .add(SessionCommand(PlaybackService.COMMAND_RETRY_STREAM, Bundle.EMPTY))
            .add(SessionCommand(PlaybackService.COMMAND_SET_SLEEP_TIMER, Bundle.EMPTY))
            .add(SessionCommand(PlaybackService.COMMAND_CANCEL_SLEEP_TIMER, Bundle.EMPTY))
            .add(SessionCommand(PlaybackService.COMMAND_TOGGLE_FAVORITE, Bundle.EMPTY))
            .build()
        val playerCommands = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
            .remove(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
            .remove(Player.COMMAND_SEEK_BACK)
            .remove(Player.COMMAND_SEEK_FORWARD)
            .remove(Player.COMMAND_SEEK_TO_DEFAULT_POSITION)
            .remove(Player.COMMAND_SEEK_TO_MEDIA_ITEM)
            .remove(Player.COMMAND_SEEK_TO_PREVIOUS)
            .remove(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .remove(Player.COMMAND_SEEK_TO_NEXT)
            .remove(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .build()
        return MediaSession.ConnectionResult.accept(
            commands,
            playerCommands
        )
    }

    @OptIn(UnstableApi::class)
    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        isForPlayback: Boolean
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
        coroutineScope.launch(Dispatchers.IO) {
            try {
                val lastPlayed = playbackSettingsRepository.getLastPlayedStream()
                    ?: throw IllegalStateException("No previous stream is available to resume")
                val extras = Bundle().apply {
                    lastPlayed.userLogin?.let { putString("userLogin", it) }
                    lastPlayed.startedAtEpochMs?.let { putLong(EXTRA_STARTED_AT_MS, it) }
                }
                val metadata = MediaMetadata.Builder()
                    .setTitle(lastPlayed.title)
                    .setArtist(lastPlayed.artist)
                    .setArtworkUri(lastPlayed.artworkUrl?.let(Uri::parse))
                    .setExtras(extras)
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                    .build()
                val item = if (isForPlayback) {
                    if (!networkMonitor.awaitOnline(RESUME_NETWORK_WAIT_MS)) {
                        withContext(Dispatchers.Main) { showOfflineError(mediaSession) }
                        throw offlinePlaybackException()
                    }
                    val login = lastPlayed.userLogin?.takeIf { it.isNotBlank() }
                        ?: lastPlayed.mediaId
                    val resolvedUrl = resolveWithRetry(login, RESUME_RESOLVE_ATTEMPTS)
                    if (resolvedUrl == null && !networkMonitor.isOnline()) {
                        withContext(Dispatchers.Main) { showOfflineError(mediaSession) }
                        throw offlinePlaybackException()
                    }
                    if (resolvedUrl == null) {
                        withContext(Dispatchers.Main) {
                            showPlaybackFailure(
                                mediaSession,
                                "This stream is currently offline. Select another channel or Retry."
                            )
                        }
                        throw PlaybackException(
                            "This stream is currently offline.",
                            null,
                            PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                        )
                    }
                    val resumedItem = createLiveMediaItem(
                        mediaId = lastPlayed.mediaId,
                        title = lastPlayed.title,
                        artist = lastPlayed.artist,
                        artwork = lastPlayed.artworkUrl?.let(Uri::parse) ?: Uri.EMPTY,
                        streamUrl = Uri.parse(resolvedUrl),
                        startedAtMs = lastPlayed.startedAtEpochMs,
                        userLogin = login
                    )
                    withContext(Dispatchers.Main) {
                        retryButtonVisible = false
                        mediaSession.setPlaybackException(null)
                        updateMediaButtons(mediaSession, resumedItem)
                    }
                    resumedItem
                } else {
                    MediaItem.Builder()
                        .setMediaId(lastPlayed.mediaId)
                        .setMediaMetadata(metadata)
                        .build()
                }
                future.set(
                    MediaSession.MediaItemsWithStartPosition(
                        listOf(item),
                        0,
                        C.TIME_UNSET
                    )
                )
            } catch (error: Exception) {
                future.setException(error)
            }
        }
        return future
    }

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle
    ): ListenableFuture<SessionResult> {
        when (customCommand.customAction) {
            PlaybackService.COMMAND_RETRY_STREAM -> return retryPlayback(session, controller)
            PlaybackService.COMMAND_TOGGLE_FAVORITE -> return toggleFavorite(session, args)
            PlaybackService.COMMAND_SET_SLEEP_TIMER -> {
                val duration = args.getLong("duration_ms").coerceAtLeast(60_000L)
                sleepTimerJob?.cancel()
                sleepTimerJob = coroutineScope.launch {
                    playbackSettingsRepository.setSleepTimerDeadline(System.currentTimeMillis() + duration)
                    delay(duration)
                    session.player.pause()
                    playbackSettingsRepository.setSleepTimerDeadline(null)
                }
            }
            PlaybackService.COMMAND_CANCEL_SLEEP_TIMER -> {
                sleepTimerJob?.cancel()
                sleepTimerJob = null
                coroutineScope.launch { playbackSettingsRepository.setSleepTimerDeadline(null) }
            }
            else -> return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
        }
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    private fun retryPlayback(
        session: MediaSession,
        controller: MediaSession.ControllerInfo
    ): ListenableFuture<SessionResult> {
        val resultFuture = SettableFuture.create<SessionResult>()
        coroutineScope.launch(Dispatchers.IO) {
            if (!networkMonitor.awaitOnline(RETRY_NETWORK_WAIT_MS)) {
                withContext(Dispatchers.Main) { showOfflineError(session) }
                resultFuture.set(SessionResult(SessionError.ERROR_IO))
                return@launch
            }

            val requestItem = session.player.currentMediaItem?.let { current ->
                MediaItem.Builder()
                    .setMediaId(current.mediaId)
                    .setMediaMetadata(current.mediaMetadata)
                    .build()
            } ?: playbackSettingsRepository.getLastPlayedStream()?.let(::createResumptionRequestItem)
            if (requestItem == null) {
                resultFuture.set(SessionResult(SessionError.ERROR_BAD_VALUE))
                return@launch
            }

            try {
                val resolved = onSetMediaItems(
                    session,
                    controller,
                    mutableListOf(requestItem),
                    0,
                    C.TIME_UNSET
                ).await()
                withContext(Dispatchers.Main) {
                    retryButtonVisible = false
                    session.setPlaybackException(null)
                    session.player.setMediaItems(
                        resolved.mediaItems,
                        resolved.startIndex,
                        resolved.startPositionMs
                    )
                    session.player.prepare()
                    session.player.play()
                    updateMediaButtons(session)
                }
                resultFuture.set(SessionResult(SessionResult.RESULT_SUCCESS))
            } catch (error: Exception) {
                withContext(Dispatchers.Main) {
                    if (!networkMonitor.isOnline()) showOfflineError(session)
                    else handlePlayerError(
                        session,
                        PlaybackException(
                            "Unable to play this stream. Select Retry.",
                            error,
                            PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                        )
                    )
                }
                resultFuture.set(SessionResult(SessionError.ERROR_IO))
            }
        }
        return resultFuture
    }

    private fun toggleFavorite(
        session: MediaSession,
        args: Bundle
    ): ListenableFuture<SessionResult> {
        // Session callbacks run on the player's application looper. Capture the tapped item here.
        val requestedId = args.getString(MediaConstants.EXTRA_KEY_MEDIA_ID)
        val savedStream = if (requestedId == null) {
            session.player.currentMediaItem?.let(::savedStreamFromMediaItem)
        } else {
            savedStreamFromCache(requestedId)
        } ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))

        val resultFuture = SettableFuture.create<SessionResult>()
        coroutineScope.launch {
            try {
                playbackSettingsRepository.toggleFavorite(savedStream)
                resultFuture.set(SessionResult(SessionResult.RESULT_SUCCESS))
            } catch (error: CancellationException) {
                resultFuture.cancel(false)
                throw error
            } catch (error: Exception) {
                AndroidLog.w("MediaSession", "Could not update favorites", error)
                resultFuture.set(SessionResult(SessionError.ERROR_IO))
            }
        }
        return resultFuture
    }

    companion object {
        const val ROOT_AUTH = "root_auth"
        const val ROOT_GUEST = "root_guest"

        const val ROOT = "root"

        const val FOLLOWED = "FOLLOWED"
        const val FAVORITES = "FAVORITES"
        const val RECENTS = "RECENTS"
        const val TOP_GAMES = "TOP_GAMES"
        const val TOP_STREAMS = "TOP_STREAMS"
        const val SEARCH = "search"

        private const val GAME_PREFIX = "game:"
        private const val SEARCH_PREFIX = "search:"
        private const val OFFLINE_RETRY_PREFIX = "offline-retry:"

        fun supportsGuestLanguage(parentId: String): Boolean =
            parentId == TOP_STREAMS || parentId.startsWith(GAME_PREFIX)

        private const val EXTRA_STARTED_AT_MS = "startedAtMs"

        // Hard cap so we don't load huge lists even if pageSize is very large.
        private const val HARD_MAX_ITEMS = 150
        private const val DEFAULT_PAGE_SIZE = 50
        private const val RESUME_NETWORK_WAIT_MS = 12_000L
        private const val RETRY_NETWORK_WAIT_MS = 8_000L
        private const val RESUME_RESOLVE_ATTEMPTS = 3
        private const val USER_PLAY_NETWORK_WAIT_MS = 2_000L
        private const val USER_PLAY_RESOLVE_ATTEMPTS = 2
    }

    // Cache cursors for pagination (parentId -> list of cursors by page)
    private val cursorCache = ConcurrentHashMap<String, MutableList<String?>>()

    // -------------------- Library Root --------------------

    @OptIn(UnstableApi::class)
    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<MediaItem>> {

        // âœ… Always return the same root id so Android Auto subscriptions remain valid
        val rootExtras = Bundle().apply {
            putBoolean("android.media.browse.CONTENT_STYLE_SUPPORTED", true)
            putInt(
                MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
                MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
            )
            putInt(
                MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
            )
        }
        val libraryParams = MediaLibraryService.LibraryParams.Builder()
            .setExtras(rootExtras)
            .build()

        val rootItem = MediaItem.Builder()
            .setMediaId(ROOT)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("Streamer Audio")
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .build()
            )
            .build()

        return Futures.immediateFuture(LibraryResult.ofItem(rootItem, libraryParams))
    }

    // -------------------- Search --------------------

    @OptIn(UnstableApi::class)
    override fun onSearch(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<Void>> {
        AndroidLog.d("MediaSession", "onSearch called with query: '$query'")
        session.notifySearchResultChanged(browser, query, if (networkMonitor.isOnline()) 0 else 1, params)
        return Futures.immediateFuture(LibraryResult.ofVoid())
    }

    @OptIn(UnstableApi::class)
    override fun onGetSearchResult(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()

        coroutineScope.future(Dispatchers.IO) {
            if (!networkMonitor.isOnline()) {
                val retryTarget = "$SEARCH_PREFIX${Uri.encode(query)}"
                future.set(
                    LibraryResult.ofItemList(
                        listOf(createOfflineRetryItem(retryTarget)).toImmutable(),
                        params
                    )
                )
                return@future
            }
            val accessToken = tokenStore.read()?.accessToken
            val bearer = accessToken?.takeIf { it.isNotBlank() }?.let { "Bearer $it" }

            if (bearer == null) {
                future.set(LibraryResult.ofItemList(emptyList(), params))
                return@future
            }

            val effectivePageSize = normalizePageSize(pageSize)
            val maxPlayable = effectivePageSize

            val state = awaitNonLoading(searchTwitchChannelsUseCase(bearer, Constants.TWITCH_CLIENT_ID, query, null))
            when (state) {
                is ResponseState.Error -> future.set(LibraryResult.ofItemList(emptyList(), params))
                is ResponseState.Success -> {
                    val (channels, _) = state.data ?: Pair(emptyList(), null)
                    val items = mutableListOf<MediaItem>()
                    channels.filter { it.isLive }.forEach { c ->
                        if (items.size >= maxPlayable) return@forEach
                        val art = c.thumbnailUrl?.let { u -> try { Uri.parse(u) } catch (_: Exception) { null } }
                        items.add(
                            createPlayableStreamItem(
                                mediaId = c.id,
                                title = c.title.orEmpty().ifBlank { "Live" },
                                artist = c.displayName,
                                artwork = art,
                                userLogin = c.broadcasterLogin
                            )
                        )
                    }
                    future.set(LibraryResult.ofItemList(items.toImmutable(), params))
                }
                else -> future.set(LibraryResult.ofItemList(emptyList(), params))
            }
        }

        return future
    }

    // -------------------- Children (Browse) --------------------

    override fun onGetItem(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String
    ): ListenableFuture<LibraryResult<MediaItem>> {
        val folder = savedFolders.firstOrNull { it.mediaId == mediaId }
            ?: return super.onGetItem(session, browser, mediaId)
        // Media3 validates the browsable item before registering a subscription.
        return Futures.immediateFuture(LibraryResult.ofItem(folder, null))
    }

    @OptIn(UnstableApi::class)
    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {

        if (parentId.startsWith(OFFLINE_RETRY_PREFIX)) {
            val retryParentId = Uri.decode(parentId.removePrefix(OFFLINE_RETRY_PREFIX))
            if (networkMonitor.isOnline()) {
                return onGetChildren(session, browser, retryParentId, page, pageSize, params)
            }
            return Futures.immediateFuture(
                LibraryResult.ofItemList(listOf(createOfflineRetryItem(retryParentId)).toImmutable(), params)
            )
        }

        AndroidLog.d("MediaSession", "onGetChildren: parentId='$parentId', page=$page, pageSize=$pageSize, browserPackage=${browser.packageName}")

        val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
        coroutineScope.future(Dispatchers.IO) {

            val authSession = tokenStore.read()
            val accessToken = authSession?.accessToken
            val loggedinUserId = authSession?.userId
            val bearer = accessToken?.takeIf { it.isNotBlank() }?.let { "Bearer $it" }

            AndroidLog.d("MediaSession", "onGetChildren auth check: userIdPresent=${!loggedinUserId.isNullOrBlank()}, authenticated=${bearer != null}")

            val effectivePageSize = normalizePageSize(pageSize)
            val hardCap = minOf(effectivePageSize, HARD_MAX_ITEMS).coerceAtLeast(1)

            // Root menu
            if (parentId == ROOT || parentId == ROOT_AUTH || parentId == ROOT_GUEST) {
                val nodes = savedFolders.toMutableList()
                if (bearer != null && !loggedinUserId.isNullOrBlank()) {
                    nodes.add(createBrowsableItem(FOLLOWED, "Following", "Live channels you follow"))
                }
                nodes.add(createBrowsableItem(TOP_GAMES, "Categories", "Browse streams by game"))
                nodes.add(createBrowsableItem(TOP_STREAMS, "Live", "Most-watched live streams"))
                if (bearer != null) nodes.add(createBrowsableItem(SEARCH, "Search", "Search live channels"))

                future.set(LibraryResult.ofItemList(nodes.toImmutable(), params))
                return@future
            }

            if (parentId == FAVORITES || parentId == RECENTS) {
                val saved = if (parentId == FAVORITES) {
                    playbackSettingsRepository.settings.value.favoriteStreams
                } else {
                    playbackSettingsRepository.settings.value.recentStreams
                }
                val fromIndex = (page.coerceAtLeast(0) * hardCap).coerceAtMost(saved.size)
                val savedPage = saved.drop(fromIndex).take(hardCap)
                val statuses = savedChannelStatusRepository.load(savedPage)
                val items = savedPage.map { stream ->
                    createSavedStreamItem(stream, statuses[stream.stableKey] ?: SavedChannelStatus.UNAVAILABLE)
                }
                future.set(LibraryResult.ofItemList(items.toImmutable(), params))
                return@future
            }

            if (!networkMonitor.isOnline()) {
                future.set(
                    LibraryResult.ofItemList(
                        listOf(createOfflineRetryItem(parentId)).toImmutable(),
                        params
                    )
                )
                return@future
            }

            val language = playbackSettingsRepository.settings.value.guestStreamLanguage
                ?.takeIf { bearer == null && supportsGuestLanguage(parentId) }
            val cursorKey = if (language == null) parentId else "$parentId:language=$language:size=$hardCap"
            // A cursor is only valid for the query that produced it.
            val cursor = getCursorForPage(cursorKey, page)
            if (language != null && page > 0 && cursor == null) {
                future.set(LibraryResult.ofItemList(emptyList(), params))
                return@future
            }

            AndroidLog.d("MediaSession", "Loading page $page with cursor: ${cursor?.take(10)}, requested pageSize=$pageSize, normalized hardCap=$hardCap")

            // Load items - keep fetching until we have pageSize items or run out
            val allItems = mutableListOf<MediaItem>()
            var currentCursor = cursor
            var finalCursor: String? = null
            var fetchCount = 0

            // Fetch until we have enough items or no more available
            while (allItems.size < hardCap && (language == null || fetchCount < 5)) {
                fetchCount++
                AndroidLog.d("MediaSession", "Fetch #$fetchCount: current size=${allItems.size}, need ${hardCap - allItems.size} more")

                val (items, nextCursor) = if (language == null) {
                    loadSinglePage(parentId, bearer, loggedinUserId, currentCursor, hardCap - allItems.size)
                } else {
                    try {
                        loadGuestLanguagePage(parentId, language, currentCursor, hardCap - allItems.size)
                    } catch (error: CancellationException) {
                        future.cancel(false)
                        throw error
                    } catch (error: Exception) {
                        if (!networkMonitor.isOnline()) {
                            future.set(LibraryResult.ofItemList(listOf(createOfflineRetryItem(parentId)), params))
                        } else {
                            future.set(LibraryResult.ofError(SessionError(
                                SessionError.ERROR_IO, "Couldn't load streams for this language."
                            )))
                        }
                        return@future
                    }
                }

                AndroidLog.d("MediaSession", "Fetch #$fetchCount: got ${items.size} items, nextCursor=${nextCursor?.take(10)}")

                if (items.isEmpty() && (language == null || nextCursor.isNullOrBlank())) {
                    AndroidLog.d("MediaSession", "Fetch #$fetchCount: No items returned, stopping")
                    finalCursor = null
                    break
                }

                    items.forEach { item ->
                        if (allItems.none { existing -> existing.mediaId == item.mediaId }) {
                            allItems.add(item)
                        }
                    }
                finalCursor = nextCursor?.takeUnless { language != null && it == currentCursor }

                if (finalCursor.isNullOrBlank()) {
                    AndroidLog.d("MediaSession", "Fetch #$fetchCount: No more cursor, stopping (reached end of content)")
                    break
                }

                // Check if we've hit our target
                if (allItems.size >= hardCap) {
                    AndroidLog.d("MediaSession", "Fetch #$fetchCount: Reached hardCap of $hardCap items, stopping (more content available)")
                    break
                }

                // Continue fetching to fill the page
                AndroidLog.d("MediaSession", "Fetch #$fetchCount: Have ${allItems.size}/$hardCap items, cursor exists, continuing...")
                currentCursor = finalCursor
            }

            // Store the cursor for the next page (if more items exist)
            if (language != null || !finalCursor.isNullOrBlank()) {
                storeCursorForPage(cursorKey, page + 1, finalCursor)
                AndroidLog.d("MediaSession", "Stored cursor for page ${page + 1}")
            }

            AndroidLog.d("MediaSession", "Returning ${allItems.size} items for page $page (requested $pageSize, hardCap $hardCap) after $fetchCount fetches, hasMore=${!finalCursor.isNullOrBlank()}")
            val resultItems = if (allItems.isEmpty() && !networkMonitor.isOnline()) {
                listOf(createOfflineRetryItem(parentId))
            } else {
                allItems
            }
            future.set(LibraryResult.ofItemList(resultItems.toImmutable(), params))
        }

        return future
    }

    private fun normalizePageSize(pageSize: Int): Int {
        return when {
            pageSize <= 0 -> DEFAULT_PAGE_SIZE
            // Android Auto often requests Int.MAX_VALUE meaning "give me everything"
            // Return more items so AA knows there's content
            pageSize == Int.MAX_VALUE -> HARD_MAX_ITEMS  // Return 250 items
            pageSize > HARD_MAX_ITEMS -> HARD_MAX_ITEMS  // Cap at 250
            else -> pageSize
        }
    }

    // -------------------- Cursor management for pagination --------------------

    private fun getCursorForPage(parentId: String, page: Int): String? {
        if (page == 0) return null // First page always starts with null cursor
        val cursors = cursorCache[parentId] ?: return null
        return cursors.getOrNull(page)
    }

    private fun storeCursorForPage(parentId: String, page: Int, cursor: String?) {
        cursorCache.compute(parentId) { _, existing ->
            val cursors = existing.orEmpty().take(page).toMutableList()
            while (cursors.size < page) cursors.add(null)
            cursors.add(cursor)
            cursors
        }
    }

    // -------------------- Playback --------------------

    @OptIn(UnstableApi::class)
    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {

        val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
        val mediaId = mediaItems.firstOrNull()?.mediaId.toString()
        val existingUri = mediaItems.firstOrNull()?.localConfiguration?.uri

        val accessToken = tokenStore.read()?.accessToken
        val bearer = accessToken?.takeIf { it.isNotBlank() }?.let { "Bearer $it" }

        if (existingUri != null) {
            future.set(MediaSession.MediaItemsWithStartPosition(mediaItems, 0, 0L))
            return future
        }

        val childItems = mutableListOf<MediaItem>()
        coroutineScope.future(Dispatchers.IO) {
            try {
                if (!networkMonitor.awaitOnline(USER_PLAY_NETWORK_WAIT_MS)) {
                    withContext(Dispatchers.Main) { showOfflineError(mediaSession) }
                    throw offlinePlaybackException()
                }
                // Unauthenticated playback
                if (bearer == null) {
                    val incomingMeta = mediaItems.firstOrNull()?.mediaMetadata
                    val extras = incomingMeta?.extras
                    val cached = playableCache[mediaId]

                    val streamerLogin = (
                            extras?.getString("userLogin")
                                ?: cached?.userLogin
                                ?: mediaId
                            ).trim().lowercase()

                    val title = incomingMeta?.title?.toString()
                        ?.takeIf { it.isNotBlank() }
                        ?: cached?.title
                        ?: "Live"

                    val artist = incomingMeta?.artist?.toString()
                        ?.takeIf { it.isNotBlank() }
                        ?: cached?.artist
                        ?: streamerLogin

                    val startedAtMs =
                        extras?.getLong(EXTRA_STARTED_AT_MS)?.takeIf { it > 0 }
                            ?: cached?.startedAtMs
                    val gameName = extras?.getString("gameName")

                    // Playback artwork is the channel avatar only. Stream thumbnails are list artwork.
                    val avatar = getAvatarUriUnauth(streamerLogin)
                    val artwork = avatar ?: Uri.EMPTY

                    val finalUrl = resolveWithRetry(streamerLogin, USER_PLAY_RESOLVE_ATTEMPTS)

                    if (finalUrl != null) {
                        val mediaItem = createLiveMediaItem(
                            mediaId = mediaId,
                            title = title,
                            artist = artist,
                            artwork = artwork,
                            streamUrl = Uri.parse(finalUrl),
                            startedAtMs = startedAtMs,
                            userLogin = streamerLogin
                        )
                        rememberLastPlayed(mediaId, title, artist, artwork, streamerLogin, startedAtMs, gameName)
                        childItems.add(mediaItem)
                        withContext(Dispatchers.Main) {
                            retryButtonVisible = false
                            mediaSession.setPlaybackException(null)
                            updateMediaButtons(mediaSession, mediaItem)
                        }
                        if (!future.isDone) {
                            future.set(MediaSession.MediaItemsWithStartPosition(childItems, 0, 0L))
                        }
                    } else {
                        withContext(Dispatchers.Main) {
                            if (!networkMonitor.isOnline()) showOfflineError(mediaSession)
                            else showPlaybackFailure(mediaSession, "This stream is unavailable. Select Retry.")
                        }
                        if (!future.isDone) future.setException(Exception("Failed to fetch stream URL"))
                    }
                    return@future
                }

                // Authenticated playback
                val requestedLogin = mediaItems.firstOrNull()?.mediaMetadata?.extras
                    ?.getString("userLogin")
                    ?.takeIf { it.isNotBlank() }
                val userResult = awaitNonLoading(twitchUserUseCase(
                    if (requestedLogin == null) mediaId else null,
                    requestedLogin,
                    bearer,
                    Constants.TWITCH_CLIENT_ID
                ))
                val user = (userResult as? ResponseState.Success)?.data?.firstOrNull()
                    ?: throw IllegalStateException("Unable to load channel details")
                val loginName = user.login.trim().lowercase()
                val finalUrl = resolveWithRetry(loginName, USER_PLAY_RESOLVE_ATTEMPTS)
                    ?: throw IllegalStateException("Failed to fetch stream URL")
                val detailsResult = awaitNonLoading(
                    twitchStreamsDetailsUseCase(user.id, bearer, Constants.TWITCH_CLIENT_ID)
                )
                val details = (detailsResult as? ResponseState.Success)?.data?.firstOrNull()
                val incomingMetadata = mediaItems.firstOrNull()?.mediaMetadata
                val title = details?.title?.takeIf { it.isNotBlank() }
                    ?: incomingMetadata?.title?.toString().orEmpty().ifBlank { "Live" }
                val userName = details?.userName?.takeIf { it.isNotBlank() }
                    ?: user.displayName.ifBlank { loginName }
                val startedAtMs = parseTwitchIsoToMs(details?.startedAt)
                    ?: incomingMetadata?.extras?.getLong(EXTRA_STARTED_AT_MS)?.takeIf { it > 0 }
                val artworkUri = runCatching { Uri.parse(user.profileImageUrl) }.getOrDefault(Uri.EMPTY)
                val mediaItem = createLiveMediaItem(
                    mediaId = mediaId,
                    title = title,
                    artist = userName,
                    artwork = artworkUri,
                    streamUrl = Uri.parse(finalUrl),
                    startedAtMs = startedAtMs,
                    userLogin = loginName
                )
                rememberLastPlayed(
                    mediaId,
                    title,
                    userName,
                    artworkUri,
                    loginName,
                    startedAtMs,
                    details?.gameName ?: incomingMetadata?.extras?.getString("gameName")
                )
                childItems.add(mediaItem)
                withContext(Dispatchers.Main) {
                    retryButtonVisible = false
                    mediaSession.setPlaybackException(null)
                    updateMediaButtons(mediaSession, mediaItem)
                }
                if (!future.isDone) {
                    future.set(MediaSession.MediaItemsWithStartPosition(childItems, 0, 0L))
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (!networkMonitor.isOnline()) showOfflineError(mediaSession)
                    else showPlaybackFailure(mediaSession, "Unable to play this stream. Select Retry.")
                }
                if (!future.isDone) future.setException(e)
            }
        }

        return future
    }

    private suspend fun loadGuestLanguagePage(
        parentId: String, language: String, cursor: String?, count: Int
    ): Pair<List<MediaItem>, String?> {
        val gameId = parentId.takeIf { it.startsWith(GAME_PREFIX) }?.removePrefix(GAME_PREFIX)
        val result = getBackendTopStreamsUseCase.byLanguage(language, gameId, cursor, count.coerceAtMost(100))
        return result.data.map { stream ->
            createPlayableStreamItem(
                mediaId = stream.userLogin.ifBlank { stream.id },
                title = stream.title,
                artist = stream.userName,
                artwork = Uri.parse(stream.thumbnailUrl),
                viewerCount = stream.viewerCount.toString(),
                gameName = stream.gameName,
                userLogin = stream.userLogin,
                startedAtMs = parseTwitchIsoToMs(stream.startedAt)
            )
        } to result.pagination?.cursor
    }

    // -------------------- Single page loader (cursor-based pagination) --------------------

    private suspend fun loadSinglePage(
        parentId: String,
        bearer: String?,
        loggedinUserId: String?,
        cursor: String?,
        maxItems: Int
    ): Pair<List<MediaItem>, String?> {

        if (maxItems <= 0) return Pair(emptyList(), null)
        if (parentId == SEARCH) return Pair(emptyList(), null)

        // FOLLOWED streams
        if (parentId == FOLLOWED) {
            if (bearer.isNullOrBlank() || loggedinUserId.isNullOrBlank()) return Pair(emptyList(), null)

            val state = awaitNonLoading(twitchStreamsUseCase(loggedinUserId, bearer, Constants.TWITCH_CLIENT_ID, cursor))
            return when (state) {
                is ResponseState.Error -> Pair(emptyList(), null)
                is ResponseState.Success -> {
                    val (streams, nextCursor) = state.data ?: Pair(emptyList(), null)
                    val items = streams.take(maxItems).map { d ->
                        createPlayableStreamItem(
                            mediaId = d.userId,
                            title = d.title,
                            artist = d.userName,
                            artwork = Uri.parse(d.thumbnailUrl.replace("{width}", "440").replace("{height}", "248")),
                            viewerCount = d.viewerCount.toString(),
                            gameName = d.gameName,
                            userLogin = d.userLogin
                        )
                    }
                    Pair(items, nextCursor)
                }
                else -> Pair(emptyList(), null)
            }
        }

        // TOP_STREAMS
        if (parentId == TOP_STREAMS) {
            if (bearer.isNullOrBlank()) {
                // Backend response
                val state = awaitNonLoading(getBackendTopStreamsUseCase(cursor))
                return when (state) {
                    is ResponseState.Error -> Pair(emptyList(), null)
                    is ResponseState.Success -> {
                        val (streams, nextCursor) = state.data ?: Pair(emptyList(), null)
                        val items = streams.take(maxItems).map { stream ->
                            val art = try { Uri.parse(stream.thumbnailUrl) } catch (_: Exception) { null }
                            val playbackId = stream.userLogin.takeIf { it.isNotBlank() } ?: stream.id
                            val startedAtMs = parseTwitchIsoToMs(stream.startedAt)

                            createPlayableStreamItem(
                                mediaId = playbackId,
                                title = stream.title,
                                artist = stream.userName,
                                artwork = art,
                                viewerCount = stream.viewerCount.toString(),
                                gameName = stream.gameName,
                                userLogin = stream.userLogin,
                                startedAtMs = startedAtMs
                            )
                        }
                        Pair(items, nextCursor)
                    }
                    else -> Pair(emptyList(), null)
                }
            } else {
                // Twitch API response
                val state = awaitNonLoading(getTopStreamsUseCase(bearer, Constants.TWITCH_CLIENT_ID, cursor))
                return when (state) {
                    is ResponseState.Error -> Pair(emptyList(), null)
                    is ResponseState.Success -> {
                        val (streams, nextCursor) = state.data ?: Pair(emptyList(), null)
                        val items = streams.take(maxItems).map { stream ->
                            createPlayableStreamItem(
                                mediaId = stream.userId,
                                title = stream.title,
                                artist = stream.userName,
                                artwork = Uri.parse(stream.thumbnailUrl.replace("{width}", "440").replace("{height}", "248")),
                                viewerCount = stream.viewerCount.toString(),
                                gameName = stream.gameName,
                                userLogin = stream.userLogin
                            )
                        }
                        Pair(items, nextCursor)
                    }
                    else -> Pair(emptyList(), null)
                }
            }
        }

        // TOP_GAMES
        if (parentId == TOP_GAMES) {
            // The backend enriches categories with aggregate viewer counts and works for
            // both guests and authenticated users, keeping Browse visually consistent.
            val state = awaitNonLoading(getBackendCategoriesUseCase(cursor))
            return when (state) {
                is ResponseState.Error -> Pair(emptyList(), null)
                is ResponseState.Success -> {
                    val (games, nextCursor) = state.data ?: Pair(emptyList(), null)
                    val items = games.take(maxItems).map { game ->
                        val art = try { Uri.parse(game.boxArtUrl) } catch (_: Exception) { null }
                        createBrowsableItem(
                            mediaId = "$GAME_PREFIX${game.id}",
                            title = game.name,
                            artwork = art,
                            viewerCount = game.viewers.toString()
                        )
                    }
                    Pair(items, nextCursor)
                }
                else -> Pair(emptyList(), null)
            }
        }

        // GAME streams (game:123 format)
        if (parentId.startsWith(GAME_PREFIX)) {
            val gameId = parentId.removePrefix(GAME_PREFIX)

            if (bearer.isNullOrBlank()) {
                // Backend response
                val state = awaitNonLoading(getBackendChannelsUseCase(gameId, cursor))
                return when (state) {
                    is ResponseState.Error -> Pair(emptyList(), null)
                    is ResponseState.Success -> {
                        val (channels, nextCursor) = state.data ?: Pair(emptyList(), null)
                        val items = channels.take(maxItems).map { channel ->
                            val art = try { Uri.parse(channel.thumbnailUrl) } catch (_: Exception) { null }
                            val playbackId = channel.userLogin.takeIf { it.isNotBlank() } ?: channel.id
                            val startedAtMs = parseTwitchIsoToMs(channel.startedAt)

                            createPlayableStreamItem(
                                mediaId = playbackId,
                                title = channel.title,
                                artist = channel.userName,
                                artwork = art,
                                viewerCount = channel.viewerCount.toString(),
                                gameName = channel.gameName,
                                userLogin = channel.userLogin,
                                startedAtMs = startedAtMs
                            )
                        }
                        Pair(items, nextCursor)
                    }
                    else -> Pair(emptyList(), null)
                }
            } else {
                // Twitch API response
                val state = awaitNonLoading(getStreamsByGameUseCase(bearer, Constants.TWITCH_CLIENT_ID, gameId, cursor))
                return when (state) {
                    is ResponseState.Error -> Pair(emptyList(), null)
                    is ResponseState.Success -> {
                        val (channels, nextCursor) = state.data ?: Pair(emptyList(), null)
                        val items = channels.take(maxItems).map { channel ->
                            createPlayableStreamItem(
                                mediaId = channel.userId,
                                title = channel.title,
                                artist = channel.userName,
                                artwork = Uri.parse(channel.thumbnailUrl.replace("{width}", "440").replace("{height}", "248")),
                                viewerCount = channel.viewerCount.toString(),
                                gameName = channel.gameName,
                                userLogin = channel.userLogin
                            )
                        }
                        Pair(items, nextCursor)
                    }
                    else -> Pair(emptyList(), null)
                }
            }
        }

        // SEARCH
        if (parentId.startsWith(SEARCH_PREFIX)) {
            if (bearer.isNullOrBlank()) return Pair(emptyList(), null)

            val encoded = parentId.removePrefix(SEARCH_PREFIX)
            val query = try { URLDecoder.decode(encoded, "UTF-8") } catch (_: Exception) { encoded }

            val state = awaitNonLoading(searchTwitchChannelsUseCase(bearer, Constants.TWITCH_CLIENT_ID, query, cursor))
            return when (state) {
                is ResponseState.Error -> Pair(emptyList(), null)
                is ResponseState.Success -> {
                    val (channels, nextCursor) = state.data ?: Pair(emptyList(), null)
                    val items = channels.filter { it.isLive }.take(maxItems).map { c ->
                        val art = c.thumbnailUrl?.let { u -> try { Uri.parse(u) } catch (_: Exception) { null } }
                        createPlayableStreamItem(
                            mediaId = c.id,
                            title = c.title.orEmpty().ifBlank { "Live" },
                            artist = c.displayName,
                            artwork = art,
                            userLogin = c.broadcasterLogin
                        )
                    }
                    Pair(items, nextCursor)
                }
                else -> Pair(emptyList(), null)
            }
        }

        return Pair(emptyList(), null)
    }

    private suspend fun <T> awaitNonLoading(flow: kotlinx.coroutines.flow.Flow<ResponseState<T>>): ResponseState<T> {
        return flow.first { it !is ResponseState.Loading }
    }

    // -------------------- Unauth profile image --------------------

    private suspend fun fetchProfileImageUnauthenticated(channelLogin: String): Uri? = withContext(Dispatchers.IO) {
        try {
            var profileImageUri: Uri? = null
            getBackendProfileImageUseCase(channelLogin.lowercase()).collect { result ->
                when (result) {
                    is ResponseState.Success -> profileImageUri = result.data?.profileImageUrl?.let { Uri.parse(it) }
                    is ResponseState.Error -> AndroidLog.w("MediaSession", "Profile image fetch error: ${result.message}")
                    is ResponseState.Loading -> {}
                }
            }
            profileImageUri
        } catch (e: Exception) {
            AndroidLog.w("MediaSession", "Could not fetch profile image for $channelLogin", e)
            null
        }
    }

    private suspend fun resolveWithRetry(channelLogin: String, attempts: Int): String? {
        repeat(attempts.coerceAtLeast(1)) { attempt ->
            streamResolver.resolve(channelLogin)?.let { return it }
            if (!networkMonitor.isOnline()) return null
            if (attempt < attempts - 1) delay(1_000L * (attempt + 1))
        }
        return null
    }

    private fun offlinePlaybackException(): PlaybackException = PlaybackException(
        "Offline. Reconnect to the internet and select Retry.",
        null,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
    )

    private fun showOfflineError(session: MediaSession) {
        retryButtonVisible = true
        session.setPlaybackException(offlinePlaybackException())
        updateMediaButtons(session)
    }

    private fun showPlaybackFailure(session: MediaSession, message: String) {
        retryButtonVisible = true
        session.setPlaybackException(
            PlaybackException(message, null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        )
        updateMediaButtons(session)
    }

    private fun updateMediaButtons(session: MediaSession, item: MediaItem? = session.player.currentMediaItem) {
        val savedStream = item?.let(::savedStreamFromMediaItem)
        val isFavorite = savedStream?.stableKey?.let { key ->
            playbackSettingsRepository.settings.value.favoriteStreams.any { it.stableKey == key }
        } == true
        val buttons = buildList {
            if (retryButtonVisible) add(retryButton())
            if (savedStream != null) {
                add(
                    favoriteButton(
                        isFavorite,
                        if (isFavorite) "Remove favorite" else "Save channel"
                    )
                )
            }
        }
        session.setMediaButtonPreferences(buttons)
    }

    private fun retryButton(): CommandButton =
        CommandButton.Builder(CommandButton.ICON_SYNC)
            .setDisplayName("Retry")
            .setSessionCommand(SessionCommand(PlaybackService.COMMAND_RETRY_STREAM, Bundle.EMPTY))
            .build()

    private fun favoriteButton(isFavorite: Boolean, displayName: String): CommandButton =
        CommandButton.Builder(
            if (isFavorite) CommandButton.ICON_CHECK_CIRCLE_FILLED else CommandButton.ICON_PLUS
        )
            .setDisplayName(displayName)
            .setSessionCommand(SessionCommand(PlaybackService.COMMAND_TOGGLE_FAVORITE, Bundle.EMPTY))
            .setSlots(CommandButton.SLOT_FORWARD, CommandButton.SLOT_OVERFLOW)
            .build()

    private fun savedStreamFromCache(mediaId: String): SavedStream? {
        val cached = playableCache[mediaId] ?: return null
        val login = cached.userLogin?.takeIf { it.isNotBlank() } ?: mediaId
        return SavedStream(
            mediaId = mediaId,
            userLogin = login,
            title = cached.title.ifBlank { "Live" },
            artist = cached.artist.ifBlank { login },
            artworkUrl = cached.artwork?.toString()?.takeIf { it.isNotBlank() },
            gameName = cached.gameName,
            savedAtEpochMs = System.currentTimeMillis()
        )
    }

    private fun savedStreamFromMediaItem(item: MediaItem): SavedStream? {
        val cached = playableCache[item.mediaId]
        val extras = item.mediaMetadata.extras
        val login = extras?.getString("userLogin")?.takeIf { it.isNotBlank() }
            ?: cached?.userLogin?.takeIf { it.isNotBlank() }
            ?: item.mediaId.takeIf { it.isNotBlank() }
            ?: return null
        val title = item.mediaMetadata.title?.toString()?.takeIf { it.isNotBlank() }
            ?: cached?.title
            ?: "Live"
        val artist = extras?.getString("displayArtist")?.takeIf { it.isNotBlank() }
            ?: cached?.artist?.takeIf { it.isNotBlank() }
            ?: item.mediaMetadata.artist?.toString()?.substringBefore(" - ")?.takeIf { it.isNotBlank() }
            ?: login
        return SavedStream(
            mediaId = item.mediaId,
            userLogin = login,
            title = title,
            artist = artist,
            artworkUrl = item.mediaMetadata.artworkUri?.toString()?.takeIf { it.isNotBlank() }
                ?: cached?.artwork?.toString()?.takeIf { it.isNotBlank() },
            gameName = extras?.getString("gameName") ?: cached?.gameName,
            savedAtEpochMs = System.currentTimeMillis()
        )
    }

    private fun createResumptionRequestItem(lastPlayed: LastPlayedStream): MediaItem {
        val extras = Bundle().apply {
            lastPlayed.userLogin?.let { putString("userLogin", it) }
            lastPlayed.startedAtEpochMs?.let { putLong(EXTRA_STARTED_AT_MS, it) }
        }
        return MediaItem.Builder()
            .setMediaId(lastPlayed.mediaId)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(lastPlayed.title)
                    .setArtist(lastPlayed.artist)
                    .setArtworkUri(lastPlayed.artworkUrl?.let(Uri::parse))
                    .setExtras(extras)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                    .setSupportedCommands(listOf(PlaybackService.COMMAND_TOGGLE_FAVORITE))
                    .build()
            )
            .build()
    }

    // -------------------- MediaItem builders --------------------

    private fun createPlayableStreamItem(
        mediaId: String,
        title: String,
        artist: String,
        artwork: Uri?,
        viewerCount: String? = null,
        gameName: String? = null,
        userLogin: String? = null,
        startedAtMs: Long? = null
    ): MediaItem {
        val meta = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)

        if (artwork != null) meta.setArtworkUri(artwork)

        val extras = Bundle().apply {
            viewerCount?.let { putString("viewerCount", it) }
            gameName?.let { putString("gameName", it) }
            userLogin?.let { putString("userLogin", it) }
            if (startedAtMs != null) putLong(EXTRA_STARTED_AT_MS, startedAtMs)
        }
        meta.setExtras(extras)

        playableCache[mediaId] = CachedPlayable(
            title = title,
            artist = artist,
            artwork = artwork,
            userLogin = userLogin,
            startedAtMs = startedAtMs,
            gameName = gameName
        )

        meta.setSupportedCommands(listOf(PlaybackService.COMMAND_TOGGLE_FAVORITE))

        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(meta.build())
            .build()
    }

    private fun createBrowsableItem(
        mediaId: String,
        title: String,
        subtitle: String? = null,
        artwork: Uri? = null,
        viewerCount: String? = null,
        tags: List<String> = emptyList()
    ): MediaItem {
        val meta = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(subtitle)
            .setIsBrowsable(true)
            .setIsPlayable(false)
        if (artwork != null) meta.setArtworkUri(artwork)
        meta.setExtras(Bundle().apply {
            viewerCount?.let { putString("viewerCount", it) }
            if (tags.isNotEmpty()) putStringArrayList("tags", ArrayList(tags))
        })

        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(meta.build())
            .build()
    }

    private fun createOfflineRetryItem(targetParentId: String): MediaItem =
        createBrowsableItem(
            mediaId = "$OFFLINE_RETRY_PREFIX${Uri.encode(targetParentId)}",
            title = "Offline",
            subtitle = "Reconnect to the internet, then select to retry"
        )

    private fun createSavedStreamItem(stream: SavedStream, status: SavedChannelStatus): MediaItem {
        val item = createPlayableStreamItem(
            mediaId = stream.mediaId,
            title = stream.title,
            artist = stream.artist,
            artwork = stream.artworkUrl?.let { runCatching { Uri.parse(it) }.getOrNull() },
            gameName = stream.gameName,
            userLogin = stream.userLogin
        )
        val metadata = item.mediaMetadata
        val extras = Bundle(metadata.extras ?: Bundle.EMPTY).apply {
            putString(SavedChannelStatus.EXTRA_KEY, status.name)
        }
        return item.buildUpon().setMediaMetadata(
            metadata.buildUpon()
                .setDisplayTitle(stream.title)
                .setSubtitle("${stream.artist} · ${context.getString(status.label)}")
                .setExtras(extras)
                .build()
        ).build()
    }

    private fun createLiveMediaItem(
        mediaId: String,
        title: String,
        artist: String,
        artwork: Uri,
        streamUrl: Uri,
        startedAtMs: Long?,
        userLogin: String
    ): MediaItem {
        val uptimeString = if (startedAtMs != null) " - ${formatUptime(startedAtMs)}" else " - Live"
        val compositeArtist = "$artist$uptimeString"
        val extras = Bundle().apply {
            if (startedAtMs != null) putLong(EXTRA_STARTED_AT_MS, startedAtMs)
            putString("userLogin", userLogin)
            putString("displayArtist", artist)
        }

        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(streamUrl)
            .setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(60_000)
                    .build()
            )
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(compositeArtist)
                    .setArtworkUri(artwork)
                    .setExtras(extras)
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                    .setSupportedCommands(listOf(PlaybackService.COMMAND_TOGGLE_FAVORITE))
                    .build()
            )
            .build()
    }

    private suspend fun rememberLastPlayed(
        mediaId: String,
        title: String,
        artist: String,
        artwork: Uri,
        userLogin: String,
        startedAtMs: Long?,
        gameName: String? = null
    ) {
        runCatching {
            playbackSettingsRepository.setLastPlayedStream(
                LastPlayedStream(
                    mediaId = mediaId,
                    title = title.ifBlank { "Live" },
                    artist = artist.ifBlank { userLogin },
                    artworkUrl = artwork.toString().takeIf { it.isNotBlank() },
                    userLogin = userLogin,
                    startedAtEpochMs = startedAtMs
                )
            )
            playbackSettingsRepository.addRecentStream(
                SavedStream(
                    mediaId = mediaId,
                    userLogin = userLogin,
                    title = title.ifBlank { "Live" },
                    artist = artist.ifBlank { userLogin },
                    artworkUrl = artwork.toString().takeIf { it.isNotBlank() },
                    gameName = gameName,
                    savedAtEpochMs = System.currentTimeMillis()
                )
            )
        }.onFailure {
            AndroidLog.w("MediaSession", "Could not save playback resumption metadata", it)
        }
    }

    private val rootMediaItem: MediaItem by lazy {
        MediaItem.Builder().setMediaId(ROOT)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("Streamer Audio")
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .build()
            )
            .build()
    }

    private fun List<MediaItem>.toImmutable(): ImmutableList<MediaItem> = ImmutableList.copyOf(this)

    private fun parseTwitchIsoToMs(iso: String?): Long? {
        if (iso.isNullOrBlank()) return null
        return try {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.parse(iso)?.time
        } catch (_: Exception) {
            null
        }
    }

    private fun formatUptime(startedAtMs: Long): String {
        val diff = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L)
        val minutes = diff / 60000
        return "${minutes / 60}h ${minutes % 60}m"
    }
}
