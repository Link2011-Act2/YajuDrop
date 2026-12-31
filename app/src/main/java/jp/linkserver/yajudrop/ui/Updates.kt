package jp.linkserver.yajudrop.ui

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import jp.linkserver.goldy.compose.*
import jp.linkserver.yajudrop.BuildConfig
import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.update.UpdateViewModel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
internal fun Updates(model: UpdateViewModel, back: () -> Unit) {
    val state by model.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val browser = LocalUriHandler.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    fun open(action: () -> Unit) {
        try {
            action()
        } catch (_: RuntimeException) {
            Toast.makeText(context, R.string.update_open_error, Toast.LENGTH_SHORT).show()
        }
    }

    // A restored activity can open directly on this page after process death.
    LaunchedEffect(model) { if (model.ui.value == UpdateUiState()) model.check() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { model.onResume() }
    UpdateOverviewScreen(
        state = state, onBack = back, strings = updateStrings(),
        onOpenUrl = { url -> open { browser.openUri(url) } },
        onAction = { action ->
            when (action) {
                UpdateAction.Download -> model.download()
                UpdateAction.CancelDownload -> model.cancel()
                UpdateAction.OpenInstallPermissionSettings -> open { context.startActivity(model.settingsIntent()) }
                UpdateAction.Install -> scope.launch {
                    model.install { intent ->
                        ensureActive()
                        check(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                        context.startActivity(intent)
                    }
                }
            }
        },
        header = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.update_current, BuildConfig.VERSION_NAME),
                    modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (state.update == null && !state.checking) {
                    TextButton(model::check) { Text(stringResource(R.string.update_check)) }
                }
            }
        }
    )
}

@Composable
private fun updateStrings() = UpdateStrings(
    title = stringResource(R.string.updates),
    back = stringResource(R.string.back),
    releaseNotes = stringResource(R.string.update_notes),
    noNotes = stringResource(R.string.update_no_notes),
    history = stringResource(R.string.update_history),
    expand = stringResource(R.string.update_expand),
    collapse = stringResource(R.string.close),
    openRelease = stringResource(R.string.update_release),
    download = stringResource(R.string.update_download),
    cancel = stringResource(R.string.cancel),
    retry = stringResource(R.string.update_retry),
    install = stringResource(R.string.update_install),
    allowInstall = stringResource(R.string.open_settings),
    permissionRequired = stringResource(R.string.update_permission),
    checking = stringResource(R.string.update_checking),
    noUpdate = stringResource(R.string.update_latest),
    noApk = stringResource(R.string.update_no_apk),
    downloading = stringResource(R.string.update_downloading),
    verifying = stringResource(R.string.update_verifying),
    preparing = stringResource(R.string.update_preparing),
    ready = stringResource(R.string.update_ready),
    handedOff = stringResource(R.string.update_opened),
    cancelled = stringResource(R.string.update_cancelled),
    incompleteHistory = stringResource(R.string.update_incomplete),
)
