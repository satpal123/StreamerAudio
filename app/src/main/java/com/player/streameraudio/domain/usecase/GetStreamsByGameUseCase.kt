package com.player.streameraudio.domain.usecase

import com.player.streameraudio.data.datasource.dto.TwitchStream
import com.player.streameraudio.data.util.ResponseState
import com.player.streameraudio.domain.repository.TwitchRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import retrofit2.HttpException
import java.io.IOException
import javax.inject.Inject

class GetStreamsByGameUseCase @Inject constructor(
    private val repository: TwitchRepository
) {
    operator fun invoke(
        authorization: String,
        clientId: String,
        gameId: String,
        after: String? = null,
        language: String? = null,
        first: Int = 50
    ): Flow<ResponseState<Pair<List<TwitchStream>, String?>>> = flow {
        try {
            emit(ResponseState.Loading())
            val response = repository.getStreamsByGame(authorization, clientId, gameId, after, language, first)
            val streams = response.streamers
            val nextCursor = response.pagination?.cursor
            emit(ResponseState.Success(Pair(streams, nextCursor)))
        } catch (e: HttpException) {
            emit(ResponseState.Error(e.localizedMessage ?: "An Unexpected Error"))
        } catch (e: IOException) {
            emit(ResponseState.Error("Internet Error"))
        }
    }
}
