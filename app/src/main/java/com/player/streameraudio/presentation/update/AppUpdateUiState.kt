package com.player.streameraudio.presentation.update

import com.player.streameraudio.data.update.GitHubApk
import java.io.File

sealed interface AppUpdateUiState {
    data object Idle : AppUpdateUiState
    data object Checking : AppUpdateUiState
    data object UpToDate : AppUpdateUiState
    data class Available(
        val versionName: String,
        val action: UpdateAction,
        val prompt: Boolean = true
    ) : AppUpdateUiState
    data class Downloading(val percent: Int?, val prompt: Boolean = false) : AppUpdateUiState
    data object ReadyToInstall : AppUpdateUiState
    data class ApkReady(val file: File, val prompt: Boolean = true) : AppUpdateUiState
    data class ApkDownloadFailed(val action: UpdateAction.DirectDownload, val prompt: Boolean = true) : AppUpdateUiState
    data class Error(val message: String) : AppUpdateUiState
}

sealed interface UpdateAction {
    data object GooglePlay : UpdateAction
    data class DirectDownload(val apk: GitHubApk) : UpdateAction
}
