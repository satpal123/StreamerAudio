package com.player.streameraudio.presentation.update

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.player.streameraudio.data.update.DirectUpdateResult
import com.player.streameraudio.data.update.GitHubApkDownloader
import com.player.streameraudio.data.update.GitHubUpdateChecker
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class GitHubUpdateViewModel @Inject constructor(
    private val checker: GitHubUpdateChecker,
    private val downloader: GitHubApkDownloader
) : ViewModel() {
    private val _state = MutableStateFlow<AppUpdateUiState>(AppUpdateUiState.Idle)
    val state = _state.asStateFlow()
    private var updateJob: Job? = null

    fun check(manual: Boolean) {
        if (updateJob?.isActive == true || (!manual && _state.value !is AppUpdateUiState.Idle)) return
        if (manual) _state.value = AppUpdateUiState.Checking
        updateJob = viewModelScope.launch {
            try {
                val cachedApk = downloader.readyApk()
                _state.value = if (cachedApk != null) {
                    AppUpdateUiState.ApkReady(cachedApk, prompt = manual)
                } else {
                    when (val update = withContext(Dispatchers.IO) { checker.check() }) {
                        is DirectUpdateResult.Available -> AppUpdateUiState.Available(
                            update.update.versionName,
                            UpdateAction.DirectDownload(update.update.apk)
                        )
                        DirectUpdateResult.UpToDate -> AppUpdateUiState.UpToDate
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                _state.value = if (manual) {
                    AppUpdateUiState.Error("Couldn't check for an APK update. Please try again.")
                } else {
                    AppUpdateUiState.Idle
                }
            }
        }
    }

    fun download(action: UpdateAction.DirectDownload) {
        if (updateJob?.isActive == true) return
        _state.value = AppUpdateUiState.Downloading(percent = null, prompt = true)
        updateJob = viewModelScope.launch {
            try {
                val file = downloader.download(action.apk) { percent ->
                    _state.update { if (it is AppUpdateUiState.Downloading) it.copy(percent = percent) else it }
                }
                _state.value = AppUpdateUiState.ApkReady(file)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                _state.value = AppUpdateUiState.ApkDownloadFailed(action)
            }
        }
    }

    fun dismissPrompt() {
        _state.update {
            when (it) {
                is AppUpdateUiState.Available -> it.copy(prompt = false)
                is AppUpdateUiState.Downloading -> it.copy(prompt = false)
                is AppUpdateUiState.ApkReady -> it.copy(prompt = false)
                is AppUpdateUiState.ApkDownloadFailed -> it.copy(prompt = false)
                else -> it
            }
        }
    }

    fun reportInstallerError() {
        _state.value = AppUpdateUiState.Error("Couldn't open the Android installer. Check for updates to try again.")
    }
}
