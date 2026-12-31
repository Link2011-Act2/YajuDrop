package jp.linkserver.yajudrop.update

import android.app.Application
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import jp.linkserver.goldy.*
import jp.linkserver.goldy.compose.*
import jp.linkserver.yajudrop.BuildConfig
import jp.linkserver.yajudrop.R
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal val updateConfig = GoldyConfig(
    repository = GitHubRepository("Link2011-Act2", "YajuDrop"),
    userAgent = "YajuDrop/" + BuildConfig.VERSION_NAME,
)

// Use the result of this check. A cached release must not mask a failed or incomplete request.
internal fun CheckOutcome.screenState(text: (Int) -> String): UpdateUiState {
    fun message(id: Int) = UpdateUiState(message = text(id))
    return when (this) {
        is CheckOutcome.Available -> GoldyState(availableUpdate = update).toUpdateUiState(updateConfig.policy)
        is CheckOutcome.NoCompatibleApk -> GoldyState(availableUpdate = UpdateCandidate(release))
            .toUpdateUiState(updateConfig.policy).copy(apkAvailable = false)
        CheckOutcome.UpToDate -> message(R.string.update_latest)
        CheckOutcome.NoPublishedReleases, CheckOutcome.NoEligibleRelease -> message(R.string.update_no_releases)
        is CheckOutcome.Throttled -> message(R.string.update_later)
        is CheckOutcome.Failure -> message(when (val cause = error) {
            GoldyError.Network -> R.string.update_network
            is GoldyError.Http -> when {
                cause.retryAtMillis != null || cause.status == 429 -> R.string.update_later
                cause.status == 404 -> R.string.update_unavailable
                else -> R.string.update_failed
            }
            else -> R.string.update_failed
        })
        CheckOutcome.Disabled, CheckOutcome.UnsupportedVersion, is CheckOutcome.Incomplete -> message(R.string.update_failed)
    }
}

internal class UpdateViewModel(app: Application, private val goldy: Goldy) : AndroidViewModel(app) {
    constructor(app: Application) : this(app, Goldy.create(app, updateConfig))

    private val downloader = ApkDownloader.create(app, updateConfig.toApkDownloadConfig())
    private val installer = ApkInstaller.create(app)
    private val state = MutableStateFlow(UpdateUiState())
    val ui = state.asStateFlow()
    private var download: Job? = null
    private var verified: VerifiedApk? = null
    private var request: InstallRequest? = null

    private fun text(id: Int) = getApplication<Application>().getString(id)
    private fun transfer(value: UpdateTransferState) = state.update { it.copy(transfer = value) }

    fun check() {
        if (state.value.checking || download != null || verified != null || request != null) return
        state.value = UpdateUiState(checking = true)
        viewModelScope.launch {
            state.value = goldy.check(CheckTrigger.Manual).screenState(::text)
        }
    }

    fun download() {
        val release = state.value.update?.release ?: return
        if (!state.value.apkAvailable || download != null || verified != null || request != null) return
        transfer(UpdateTransferState.Downloading(ApkProgress(0, null, 1)))
        download = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                verified = downloader.downloadResumable(release) { progress ->
                    transfer(if (progress.total == progress.bytes) UpdateTransferState.Verifying
                        else UpdateTransferState.Downloading(progress))
                }
                transfer(UpdateTransferState.Ready)
            } catch (cancel: CancellationException) {
                // Preserve checkpoints on lifecycle cancellation, discard only on an explicit cancel.
                if (viewModelScope.isActive) withContext(NonCancellable) {
                    try {
                        downloader.discardPartial(release)
                        transfer(UpdateTransferState.Cancelled)
                    } catch (_: Exception) {
                        transfer(UpdateTransferState.Failed(text(R.string.update_storage)))
                    }
                }
                throw cancel
            } catch (error: ApkException) {
                val label = when (error.reason) {
                    ApkFailure.Storage -> R.string.update_storage
                    ApkFailure.Http, ApkFailure.Network -> R.string.update_download_error
                    else -> R.string.update_invalid
                }
                transfer(UpdateTransferState.Failed(text(label)))
            } catch (_: java.io.IOException) {
                transfer(UpdateTransferState.Failed(text(R.string.update_download_error)))
            } finally {
                download = null
            }
        }
        download?.start()
    }

    fun cancel() { download?.cancel() }

    fun settingsIntent(): Intent = installer.unknownSourcesSettingsIntent()

    fun onResume() {
        val step = state.value.transfer
        if (step == UpdateTransferState.HandedOff ||
            step == UpdateTransferState.PermissionRequired && installer.permissionStatus() == InstallPermission.Allowed) {
            transfer(UpdateTransferState.Ready)
        }
    }

    // The screen owns the launch coroutine. Never keep an Activity or start it after leaving.
    suspend fun install(launch: (Intent) -> Unit) {
        if (state.value.transfer == UpdateTransferState.PreparingInstall || download != null) return
        val apk = verified
        if (request == null && apk == null) return
        transfer(UpdateTransferState.PreparingInstall)
        try {
            if (request == null) when (val result = installer.prepare(requireNotNull(apk))) {
                is InstallPreparation.PermissionRequired -> return transfer(UpdateTransferState.PermissionRequired)
                is InstallPreparation.Failed -> return installFailed(result.error)
                is InstallPreparation.Ready -> {
                    request = result.request
                    discardDownload()
                }
            }
            when (val result = installer.launch(checkNotNull(request), launch)) {
                InstallLaunchResult.HandedOff -> transfer(UpdateTransferState.HandedOff)
                is InstallLaunchResult.PermissionRequired -> transfer(UpdateTransferState.PermissionRequired)
                is InstallLaunchResult.Failed -> installFailed(result.error)
            }
        } finally {
            if (state.value.transfer == UpdateTransferState.PreparingInstall) transfer(UpdateTransferState.Ready)
        }
    }

    private fun installFailed(error: InstallError) {
        when (error.reason) {
            InstallFailure.InvalidFile, InstallFailure.FileChanged, InstallFailure.FileMissing, InstallFailure.ApkRejected -> {
                request = null
                discardDownload()
                transfer(UpdateTransferState.Failed(text(R.string.update_invalid)))
            }
            else -> transfer(UpdateTransferState.Failed(text(
                if (error.reason == InstallFailure.Storage) R.string.update_storage else R.string.update_install_error
            ), UpdateAction.Install))
        }
    }

    private fun discardDownload() {
        // Goldy owns the separate copy shared with the system installer.
        verified?.file?.delete()
        verified = null
    }

    override fun onCleared() = discardDownload()
}
