package jp.linkserver.yajudrop.ui

import android.Manifest.permission.RECORD_AUDIO
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.SystemClock.elapsedRealtime
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import jp.linkserver.yajudrop.MainActivity
import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.YajuDrop
import jp.linkserver.yajudrop.transfer.Route
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationSignal
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationLobby
import jp.linkserver.yajudrop.transfer.quickshare.LogoSignal
import jp.linkserver.yajudrop.transfer.quickshare.OpenYjtnpTransport
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow

internal class CalibrationRequest(val invitedBy: Int? = null, val opened: Long = elapsedRealtime())

@Composable
internal fun CalibrationInvitations(signals: Flow<Pair<CalibrationSignal, Long>>, dismissed: MutableSet<Int>,
    join: (CalibrationRequest) -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val window = LocalWindowInfo.current
    var invite by remember(signals) { mutableStateOf<CalibrationSignal?>(null) }
    var lastSeen by remember(signals) { mutableLongStateOf(0L) }
    LaunchedEffect(signals, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                signals.collect { (packet, scanned) ->
                    val current = invite
                    val open = packet.invitation && packet.count <= LogoSignal.MAX_REPLIES
                    if (current != null && current.host == packet.sender) {
                        if (open) lastSeen = scanned else invite = null
                    } else if (current == null && open && packet.host !in dismissed && window.isWindowFocused) {
                        lastSeen = scanned
                        invite = packet
                    }
                }
            } finally {
                invite = null
            }
        }
    }
    val offer = invite ?: return
    LaunchedEffect(offer) {
        while (true) {
            val left = lastSeen + CalibrationLobby.TIMEOUT - elapsedRealtime()
            if (left <= 0) break
            delay(left)
        }
        invite = null
    }
    fun dismiss() {
        dismissed.add(offer.host)
        if (dismissed.size > 64) dismissed.remove(dismissed.first())
        invite = null
    }
    AlertDialog(onDismissRequest = ::dismiss,
        title = { Text(stringResource(R.string.speaker_invitation)) },
        text = { Text(stringResource(R.string.speaker_invite_from, offer.name)) },
        confirmButton = {
            Button({ dismiss(); join(CalibrationRequest(offer.host)) }) { Text(stringResource(R.string.speaker_join)) }
        },
        dismissButton = { TextButton(::dismiss) { Text(stringResource(R.string.speaker_decline)) } })
}

@Composable
internal fun CalibrationDialog(app: YajuDrop, activity: MainActivity, request: CalibrationRequest, access: AccessPrompt?,
    warning: String?, ready: Boolean, close: () -> Unit) {
    val link = if (ready && access == null) app.hub.connection(Route.NEARBY) as? OpenYjtnpTransport else null
    val supported = remember(link) {
        link == null || runCatching {
            activity.getSystemService(BluetoothManager::class.java).adapter.isLeExtendedAdvertisingSupported
        }.getOrDefault(false)
    }
    var denied by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    val session = remember(link, attempt, warning, request) {
        if (link != null && supported && warning == null)
            SpeakerCalibration(link, app, request) else null
    }
    val permission = rememberLauncherForActivityResult(RequestPermission()) {
        denied = !it
        if (it) session?.start()
    }
    val saved by app.prefs.speakerCorrection.collectAsState()
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        if (session != null && session.step in 1 until CalibrationSignal.RESULT) {
            session.pause()
            close()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { close() }
    LaunchedEffect(session) { session?.run() }
    if (session?.expired == true) LaunchedEffect(session) { close() }
    val report = session?.result
    val step = session?.step ?: 0
    val error = session?.failed == true
    AlertDialog(onDismissRequest = close, title = {
        Text(stringResource(if (report != null) R.string.speaker_report else R.string.speaker_sync))
    }, text = {
        val view = LocalView.current
        DisposableEffect(view) {
            val previous = view.keepScreenOn
            view.keepScreenOn = true
            onDispose { view.keepScreenOn = previous }
        }
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when {
                report != null -> CalibrationResult(report)
                error -> Text(stringResource(R.string.speaker_error))
                step > 0 -> {
                    val text = when {
                        step >= CalibrationSignal.RESULT -> R.string.speaker_finishing
                        step > CalibrationSignal.BASELINE -> R.string.speaker_verifying
                        step <= CalibrationSignal.LEVEL_CHECKS -> R.string.speaker_check_volume
                        else -> R.string.speaker_running
                    }
                    Text(stringResource(text), style = MaterialTheme.typography.titleMedium)
                    LinearProgressIndicator(progress = { step.toFloat() / CalibrationSignal.RESULT },
                        modifier = Modifier.fillMaxWidth())
                }
                else -> {
                    val count = session?.count ?: 1
                    Text(when {
                        access != null -> access.message
                        warning != null -> warning
                        !supported -> stringResource(R.string.speaker_unsupported)
                        denied -> stringResource(R.string.speaker_permission)
                        count == 1 -> stringResource(R.string.speaker_wait)
                        else -> stringResource(R.string.speaker_found, count)
                    }, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
                    if (session != null && !session.canStart && !denied) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    if (request.invitedBy == null && saved != 0) {
                        TextButton({ app.prefs.setSpeakerCorrection(0) }) { Text(stringResource(R.string.speaker_reset)) }
                    }
                }
            }
        }
    }, confirmButton = {
        when {
            report != null -> TextButton(close) { Text(stringResource(R.string.done)) }
            error && request.invitedBy == null -> TextButton({ attempt++ }) { Text(stringResource(R.string.speaker_again)) }
            error -> Unit
            step > 0 -> Unit
            access != null -> TextButton(access.open) { Text(access.label) }
            denied && !activity.shouldShowRequestPermissionRationale(RECORD_AUDIO) -> TextButton({
                activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    "package:${activity.packageName}".toUri()))
            }) { Text(stringResource(R.string.open_settings)) }
            session?.canStart == true -> Button({
                if (activity.checkSelfPermission(RECORD_AUDIO) == PERMISSION_GRANTED) session.start()
                else permission.launch(RECORD_AUDIO)
            }) { Text(stringResource(R.string.speaker_begin)) }
        }
    }, dismissButton = {
        if (report == null) TextButton(close) { Text(stringResource(if (step > 0 && !error) R.string.cancel else R.string.close)) }
    })
}

@Composable
private fun CalibrationResult(report: SpeakerCalibration.Result) {
    for ((label, ms) in listOf(R.string.speaker_before to report.beforeMs, R.string.speaker_after to report.afterMs)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(label))
            Text(stringResource(R.string.speaker_ms, ms), style = MaterialTheme.typography.titleLarge)
        }
    }
    if (report.improved) {
        Text(stringResource(R.string.speaker_gain, report.beforeMs - report.afterMs),
            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.headlineSmall)
    } else Text(stringResource(R.string.speaker_no_gain))
    if (!report.complete) Text(stringResource(R.string.speaker_partial))
}
