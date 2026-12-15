package com.player.streameraudio.data.repository

import com.player.streameraudio.data.api.BackendApiService
import com.player.streameraudio.data.datasource.dto.BackendLiveChannelsResponse
import com.player.streameraudio.data.network.NetworkMonitor
import com.player.streameraudio.data.settings.SavedStream
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SavedChannelStatusRepositoryTest {
    private val backend = mockk<BackendApiService>()
    private val network = mockk<NetworkMonitor>()
    private val repository = SavedChannelStatusRepository(backend, network)

    @Test
    fun `saved channels use live results instead of saved titles`() = runTest {
        every { network.isOnline() } returns true
        coEvery {
            backend.getLiveChannels(listOf("twitchdev", "example"), emptyList())
        } returns BackendLiveChannelsResponse(listOf("twitchdev"))

        val actual = repository.load(listOf(saved(" TwitchDev "), saved("example"), saved("twitchdev")))

        assertEquals(mapOf("twitchdev" to SavedChannelStatus.LIVE, "example" to SavedChannelStatus.OFFLINE), actual)
    }

    @Test
    fun `failed checks leave the status unknown while legacy IDs still resolve`() = runTest {
        every { network.isOnline() } returns true
        coEvery { backend.getLiveChannels(emptyList(), listOf("1234")) } returns
            BackendLiveChannelsResponse(listOf("1234"))
        coEvery { backend.getLiveChannels(listOf("example"), emptyList()) } throws IOException()

        assertEquals(mapOf("1234" to SavedChannelStatus.LIVE), repository.load(listOf(saved("1234"), saved("example"))))
    }

    @Test
    fun `offline device does not call the backend`() = runTest {
        every { network.isOnline() } returns false

        assertTrue(repository.load(listOf(saved("example"))).isEmpty())
        coVerify(exactly = 0) { backend.getLiveChannels(any(), any()) }
    }

    private fun saved(login: String) = SavedStream(login, login, "Previous stream", "Channel")
}
