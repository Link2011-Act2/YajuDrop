package jp.linkserver.yajudrop.ui

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import jp.linkserver.goldy.*
import jp.linkserver.goldy.compose.*
import jp.linkserver.goldy.compose.UpdateOverviewScreen as EliefOverviewScreen
import jp.linkserver.pyrite.about.AboutUpdateCard
import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.update.*

@Composable
internal fun UpdateSection(state: GoldyState, saved: Boolean, check: () -> Unit, open: () -> Unit) {
    val update = state.availableUpdate
    val canOpen = saved || update != null
    val labels = goldyNotificationStrings()
    val status = if (saved && update == null && state.lastOutcome == null) {
        stringResource(R.string.about_update_saved)
    } else notificationStatus(state, labels.copy(
        available = update?.let { stringResource(R.string.about_update_available, it.release.tag) } ?: labels.available
    ))
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.about_update_section_title), modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
        AboutUpdateCard(
            description = stringResource(R.string.about_update_section_help),
            status = status,
            actionLabel = stringResource(if (canOpen) R.string.goldy_update_view else R.string.about_update_check_button),
            onCheck = if (canOpen) open else check,
            checking = state.checking && !canOpen,
            hasResult = state.lastOutcome != null || canOpen
        )
    }
}

@Composable
internal fun Updates(update: UpdateCandidate?, model: UpdateDownloadViewModel, foreground: Boolean, back: () -> Unit) {
    val state by model.state.collectAsStateWithLifecycle()
    val pinned by model.selection.collectAsStateWithLifecycle()
    val candidate = pinned ?: update
    LaunchedEffect(update) { model.selectCandidate(update) }
    if (foreground) LifecycleResumeEffect(model) {
        model.onForegroundChanged(true)
        onPauseOrDispose { model.onForegroundChanged(false) }
    }
    UpdateOverviewContent(candidate, state, back) { model.action(candidate, it) }
}

/** Rendering boundary: observing a saved transfer never starts it. */
@Composable
internal fun UpdateOverviewContent(candidate: UpdateCandidate?, state: UpdateDownloadState,
    onBack: () -> Unit, onAction: (UpdateAction) -> Unit) {
    val context = LocalContext.current
    val active = state.releaseIdentity == remember(candidate) { transferIdentity(candidate) }
    val strings = goldyUpdateStrings()
    val paused = if (active && state.waiting && !state.restoring) PausedDownload(
        state.retainedProgress, stringResource(R.string.goldy_transfer_paused), stringResource(R.string.goldy_transfer_restart)
    ) else null
    val presentation = UpdatePresentation(pausedDownload = paused)
    val prepared = state.preparedRequest.takeIf { candidate == null }
    val message = state.message.takeUnless { state.transfer is UpdateTransferState.Failed }
    if (prepared != null) {
        EliefOverviewScreen(
            preparedApk = prepared.metadata,
            transfer = if (state.restoring) UpdateTransferState.PreparingInstall else state.transfer,
            onBack = onBack, onAction = onAction, strings = strings, presentation = presentation, message = message
        )
        return
    }
    val ui = GoldyState(availableUpdate = candidate).toUpdateUiState(
        updateConfig.policy,
        transfer = when {
            state.restoring -> UpdateTransferState.PreparingInstall
            active -> state.transfer
            else -> UpdateTransferState.Idle
        },
        message = if (state.restoring && candidate == null) stringResource(R.string.goldy_update_loading) else message
    )
    EliefOverviewScreen(
        state = ui, onBack = onBack, onOpenUrl = { openUpdateUrl(context, it) }, onAction = onAction,
        strings = strings, presentation = presentation,
        channelLabel = if (ui.channel == ReleaseChannel.Rc) "RC" else ui.channel.name
    )
}

private fun openUpdateUrl(context: Context, url: String) {
    val uri = url.toUri()
    if (uri.scheme !in listOf("https", "http")) return
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri))
    } catch (_: RuntimeException) {
        Toast.makeText(context, R.string.update_open_error, Toast.LENGTH_SHORT).show()
    }
}
