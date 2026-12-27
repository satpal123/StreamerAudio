package com.player.streameraudio

import android.content.ComponentName
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaController
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.SessionError
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.player.streameraudio.data.repository.SavedChannelStatus
import com.player.streameraudio.service.CustomMediaLibrarySessionCallback
import com.player.streameraudio.service.PlaybackService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SavedLibrarySubscriptionTest {
    @Test
    @OptIn(UnstableApi::class)
    fun selectingAnOfflineChannelKeepsPlaybackCommandsAvailable() = runBlocking {
        withContext(Dispatchers.Main) {
            withTimeout(15_000L) {
                val context = InstrumentationRegistry.getInstrumentation().targetContext
                val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
                val failure = CompletableDeferred<SessionError>()
                val browser = MediaBrowser.Builder(context, token)
                    .setListener(object : MediaBrowser.Listener {
                        override fun onError(controller: MediaController, sessionError: SessionError) {
                            failure.complete(sessionError)
                        }
                    })
                    .buildAsync().await()

                try {
                    val offlineItem = MediaItem.Builder()
                        .setMediaId("offline_fixture")
                        .setMediaMetadata(MediaMetadata.Builder().setExtras(Bundle().apply {
                            putString(SavedChannelStatus.EXTRA_KEY, SavedChannelStatus.OFFLINE.name)
                        }).build())
                        .build()
                    browser.setMediaItem(offlineItem)

                    assertEquals(context.getString(R.string.channel_currently_offline), failure.await().message)
                    assertNull(browser.playerError)
                    assertTrue(browser.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS))
                    assertTrue(browser.isCommandAvailable(Player.COMMAND_PLAY_PAUSE))
                } finally {
                    browser.release()
                }
            }
        }
    }

    @Test
    fun savedFoldersCanResubscribeAndReceiveFreshChildrenNotifications() = runBlocking {
        withContext(Dispatchers.Main) {
            withTimeout(15_000L) {
                val context = InstrumentationRegistry.getInstrumentation().targetContext
                val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
                val updates = Channel<String>(Channel.UNLIMITED)
                val browser = MediaBrowser.Builder(context, token)
                    .setListener(object : MediaBrowser.Listener {
                        override fun onChildrenChanged(
                            browser: MediaBrowser,
                            parentId: String,
                            itemCount: Int,
                            params: LibraryParams?
                        ) {
                            updates.trySend(parentId)
                        }
                    })
                    .buildAsync().await()

                try {
                    for (folder in listOf(CustomMediaLibrarySessionCallback.FAVORITES, CustomMediaLibrarySessionCallback.RECENTS)) {
                        repeat(2) {
                            assertEquals(LibraryResult.RESULT_SUCCESS, browser.subscribe(folder, null).await().resultCode)
                            assertEquals(folder, updates.receive())
                            assertEquals(LibraryResult.RESULT_SUCCESS, browser.unsubscribe(folder).await().resultCode)
                        }
                    }
                } finally {
                    browser.release()
                }
            }
        }
    }
}
