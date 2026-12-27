package com.player.streameraudio.data.repository

import androidx.annotation.StringRes
import androidx.media3.common.MediaItem
import com.player.streameraudio.R
import com.player.streameraudio.data.api.BackendApiService
import com.player.streameraudio.data.network.NetworkMonitor
import com.player.streameraudio.data.settings.SavedStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

enum class SavedChannelStatus(@param:StringRes @get:StringRes val label: Int) {
    LIVE(R.string.live),
    OFFLINE(R.string.saved_channel_offline),
    UNAVAILABLE(R.string.saved_channel_status_unavailable);

    companion object {
        const val EXTRA_KEY = "savedChannelStatus"

        fun from(item: MediaItem): SavedChannelStatus? {
            val status = item.mediaMetadata.extras?.getString(EXTRA_KEY) ?: return null
            return entries.firstOrNull { it.name == status }
        }
    }
}

class SavedChannelStatusRepository @Inject constructor(
    private val backend: BackendApiService,
    private val network: NetworkMonitor
) {
    suspend fun load(streams: List<SavedStream>): Map<String, SavedChannelStatus> {
        if (streams.isEmpty() || !network.isOnline()) return emptyMap()

        val keys = streams.map(SavedStream::stableKey).distinct()
        // Older entries can contain a broadcaster ID in place of the login.
        val (ids, logins) = keys.partition { BROADCASTER_ID.matches(it) }
        return buildMap {
            for (batch in ids.chunked(MAX_BATCH_SIZE)) {
                putAll(loadBatch(batch, byId = true))
            }
            for (batch in logins.filter(LOGIN::matches).chunked(MAX_BATCH_SIZE)) {
                putAll(loadBatch(batch, byId = false))
            }
        }
    }

    private suspend fun loadBatch(keys: List<String>, byId: Boolean): Map<String, SavedChannelStatus> {
        val live = try {
            withTimeoutOrNull(4_000) {
                backend.getLiveChannels(
                    logins = if (byId) emptyList() else keys,
                    broadcasterIds = if (byId) keys else emptyList()
                ).live.toSet()
            } ?: return emptyMap()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return emptyMap()
        }
        return keys.associateWith { key ->
            if (key in live) SavedChannelStatus.LIVE else SavedChannelStatus.OFFLINE
        }
    }

    private companion object {
        const val MAX_BATCH_SIZE = 100
        val BROADCASTER_ID = Regex("[0-9]{1,20}")
        val LOGIN = Regex("[a-z0-9_]{1,25}")
    }
}
