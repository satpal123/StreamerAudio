package com.player.streameraudio.data.repository

import com.player.streameraudio.data.api.TwitchApiService
import com.player.streameraudio.data.settings.UserSettings
import com.player.streameraudio.data.util.ResponseState
import com.player.streameraudio.domain.usecase.GetStreamsByGameUseCase
import com.player.streameraudio.domain.usecase.GetTopStreamsUseCase
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.LinkedBlockingQueue

class TwitchLanguageFilterTest {
    private val requests = LinkedBlockingQueue<Request>()
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests.add(request)
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body("""{"data":[],"pagination":{"cursor":"next-page"}}""".toResponseBody("application/json".toMediaType()))
            .build()
    }.build()
    private val api = Retrofit.Builder()
        .baseUrl("https://api.twitch.tv/helix/")
        .client(client)
        .addConverterFactory(GsonConverterFactory.create())
        .build()
        .create(TwitchApiService::class.java)
    private val repository = TwitchRepositoryImpl(api)

    @Test
    fun `signed-in Live sends the selected language and clearing it omits the query`() = runTest {
        val useCase = GetTopStreamsUseCase(repository)
        val filtered = useCase("Bearer fixture", "client", language = "fr").last()
        assertTrue(filtered is ResponseState.Success)
        assertEquals("next-page", filtered.data?.second)
        val request = requests.remove()
        assertEquals("/helix/streams", request.url.encodedPath)
        assertEquals("fr", request.url.queryParameter("language"))
        assertEquals("Bearer fixture", request.header("Authorization"))

        val unfiltered = useCase("Bearer fixture", "client").last()
        assertTrue(unfiltered is ResponseState.Success)
        assertNull(requests.remove().url.queryParameter("language"))
    }

    @Test
    fun `signed-in category paging keeps the category and language filters`() = runTest {
        val useCase = GetStreamsByGameUseCase(repository)
        val result = useCase("Bearer fixture", "client", "509658", "previous-page", "de", 7).last()
        assertTrue(result is ResponseState.Success)
        val url = requests.remove().url
        assertEquals("509658", url.queryParameter("game_id"))
        assertEquals("de", url.queryParameter("language"))
        assertEquals("previous-page", url.queryParameter("after"))
        assertEquals("7", url.queryParameter("first"))
    }

    @Test
    fun `preferences saved before sign-in support keep the selected language`() {
        val settings = Json.decodeFromString<UserSettings>("""{"guestStreamLanguage":"fr"}""")
        assertEquals("fr", settings.streamLanguage)
    }
}
