package com.player.streameraudio.data.datasource.dto

import com.google.gson.annotations.SerializedName

data class BackendLiveChannelsResponse(
    @SerializedName("live") val live: List<String>
)
