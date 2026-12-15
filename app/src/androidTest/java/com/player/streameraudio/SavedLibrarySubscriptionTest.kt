package com.player.streameraudio

import android.content.ComponentName
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.player.streameraudio.service.CustomMediaLibrarySessionCallback
import com.player.streameraudio.service.PlaybackService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SavedLibrarySubscriptionTest {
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
