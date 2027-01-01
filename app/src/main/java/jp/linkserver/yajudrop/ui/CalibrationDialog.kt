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
import jp.linkserver.yajudrop.transfer.quickshare.OpenYjtnpTransport
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow

internal class CalibrationRequest(val invitedBy: Int? = null, val opened: Long = elapsedRealtime(),
    val advanced: Boolean = false)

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
                    val open = packet.invitation && packet.count < packet.capacity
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
        text = { Text(stringResource(if (offer.advanced) R.string.speaker_invite_advanced
            else R.string.speaker_invite_from, offer.name)) },
        confirmButton = {
            Button({ dismiss(); join(CalibrationRequest(offer.host, advanced = offer.advanced)) }) {
                Text(stringResource(R.string.speaker_join))
            }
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
    var microphone by remember { mutableStateOf(activity.checkSelfPermission(RECORD_AUDIO) == PERMISSION_GRANTED) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        microphone = activity.checkSelfPermission(RECORD_AUDIO) == PERMISSION_GRANTED
        if (microphone) denied = false
    }
    val needsMic = request.advanced && !microphone
    var attempt by remember { mutableIntStateOf(0) }
    // A receiver restart changes the radio object, not the speaker's session ID.
    var retained by remember(request, attempt) { mutableStateOf<SpeakerCalibration?>(null) }
    LaunchedEffect(request, attempt, link, supported, warning, needsMic) {
        if (needsMic) return@LaunchedEffect
        if (retained == null && link != null && supported && warning == null)
            retained = SpeakerCalibration(link, app, request)
        retained?.bind(link)
        if (link != null && warning != null && retained != null) {
            while (!link.scanning) {
                delay(3000)
                app.hub.resumeCalibrationScan()
            }
        }
    }
    val session = retained
    val permission = rememberLauncherForActivityResult(RequestPermission()) {
        microphone = it
        denied = !it
        if (it && !request.advanced) session?.start()
    }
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
        Text(stringResource(when {
            report != null -> R.string.speaker_report
            request.advanced -> R.string.speaker_advanced
            else -> R.string.speaker_sync
        }))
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
                error -> Text(stringResource(when {
                    session.disconnected -> R.string.speaker_disconnected
                    request.advanced -> R.string.speaker_range_error
                    else -> R.string.speaker_error
                }))
                step > 0 -> {
                    val text = when {
                        session?.reconnecting == true || link == null -> R.string.speaker_reconnecting
                        step >= CalibrationSignal.RESULT -> R.string.speaker_finishing
                        step > CalibrationSignal.BASELINE -> R.string.speaker_verifying
                        step <= CalibrationSignal.LEVEL_CHECKS -> R.string.speaker_check_volume
                        else -> R.string.speaker_running
                    }
                    Text(stringResource(text), style = MaterialTheme.typography.titleMedium)
                    val progress = session?.progress ?: 0
                    LinearProgressIndicator(progress = { progress.toFloat() / CalibrationSignal.RESULT },
                        modifier = Modifier.fillMaxWidth())
                }
                else -> {
                    val count = session?.count ?: 1
                    if (request.advanced) Text(stringResource(R.string.speaker_range_guide))
                    else if (request.invitedBy == null) Text(stringResource(R.string.speaker_test_tone))
                    Text(when {
                        access != null -> access.message
                        warning != null -> warning
                        !supported -> stringResource(R.string.speaker_unsupported)
                        denied || needsMic -> stringResource(R.string.speaker_permission)
                        count == 1 -> stringResource(R.string.speaker_wait)
                        else -> stringResource(R.string.speaker_found, count)
                    }, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
                    if (session != null && !session.canStart && !denied) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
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
            needsMic && supported -> Button({ permission.launch(RECORD_AUDIO) }) {
                Text(stringResource(R.string.speaker_allow_mic))
            }
            session?.canStart == true -> Button({
                if (activity.checkSelfPermission(RECORD_AUDIO) == PERMISSION_GRANTED) session.start()
                else permission.launch(RECORD_AUDIO)
            }) { Text(stringResource(R.string.speaker_begin)) }
        }
    }, dismissButton = {
        if (report == null) TextButton(close) { Text(stringResource(if (step > 0 && !error) R.string.cancel else R.string.close)) }
    })
}
