package jp.linkserver.yajudrop.ui

import android.Manifest.permission.*
import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.nfc.tech.IsoDep
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.*
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import jp.linkserver.pyrite.screen.*
import jp.linkserver.pyrite.theme.*
import jp.linkserver.yajudrop.*
import jp.linkserver.yajudrop.session.*
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.tap.Tap
import kotlinx.coroutines.*

enum class Page { HOME, SETTINGS, PRESETS, ABOUT }
enum class Tab(val label: String, val symbol: Symbol) {
    SEND("転送", Symbol.DROP), CONVERT("変換", Symbol.CONVERT), HISTORY("履歴", Symbol.HISTORY)
}

private fun permissions(route: Route) = buildList {
    if (Build.VERSION.SDK_INT >= 37) add(ACCESS_LOCAL_NETWORK)
    if (route == Route.NEARBY) {
        if (Build.VERSION.SDK_INT >= 31) addAll(listOf(BLUETOOTH_ADVERTISE, BLUETOOTH_CONNECT, BLUETOOTH_SCAN))
        if (Build.VERSION.SDK_INT >= 33) add(NEARBY_WIFI_DEVICES)
        else addAll(listOf(ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION, READ_EXTERNAL_STORAGE))
    }
}

@Composable
fun YajuApp(app: YajuDrop, activity: MainActivity) {
    val options by app.prefs.options.collectAsStateWithLifecycle()
    val frame by app.frame.collectAsStateWithLifecycle()
    val discovery by app.hub.state.collectAsStateWithLifecycle()
    val incoming by app.hub.incoming.collectAsStateWithLifecycle()
    val auth by app.confirm.collectAsStateWithLifecycle()
    val pin by app.pin.collectAsStateWithLifecycle()
    val selection by app.files.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableStateOf(Page.HOME) }
    var tab by rememberSaveable { mutableStateOf(Tab.SEND) }
    var extract by rememberSaveable { mutableStateOf(false) }
    var receive by rememberSaveable { mutableStateOf(false) }
    var missing by rememberSaveable { mutableStateOf(false) }
    var blocked by rememberSaveable { mutableStateOf(false) }
    val reduced = options.reduced || !ValueAnimator.areAnimatorsEnabled()
    val dark = when (options.theme) {
        Appearance.SYSTEM -> isSystemInDarkTheme()
        Appearance.LIGHT -> false
        Appearance.DARK -> true
    }
    SideEffect {
        WindowCompat.getInsetsController(activity.window, activity.window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
    fun denied() = permissions(options.route).filter { activity.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    val permission = rememberLauncherForActivityResult(RequestMultiplePermissions()) {
        val denied = denied()
        missing = denied.isNotEmpty()
        blocked = denied.any { !activity.shouldShowRequestPermissionRationale(it) }
        if (!missing) app.hub.start(receive)
    }
    fun askForNotifications(): Boolean {
        if (Build.VERSION.SDK_INT < 33 || activity.checkSelfPermission(POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED ||
            activity.getPreferences(0).getBoolean("askedNotification", false)) return false
        activity.getPreferences(0).edit { putBoolean("askedNotification", true) }
        return true
    }
    val notify = rememberLauncherForActivityResult(RequestPermission()) {
        app.begin(if (extract) Action.EXTRACT else Action.ENCODE)
    }
    fun convert() {
        if (Build.VERSION.SDK_INT >= 33 && askForNotifications()) notify.launch(POST_NOTIFICATIONS)
        else app.begin(if (extract) Action.EXTRACT else Action.ENCODE)
    }
    fun discover(receiving: Boolean) {
        receive = receiving
        val requested = denied().toMutableList()
        if (Build.VERSION.SDK_INT >= 33 && askForNotifications()) requested.add(POST_NOTIFICATIONS)
        if (requested.isNotEmpty()) permission.launch(requested.toTypedArray())
        else {
            missing = false
            app.hub.start(receiving)
        }
    }
    LifecycleResumeEffect(options.route) {
        if (missing && denied().isEmpty()) {
            missing = false
            if (tab == Tab.SEND && page == Page.HOME && !app.active) app.hub.start(receive)
        } else if (denied().isNotEmpty() && discovery.route != null && !app.active) {
            app.hub.stop()
            missing = true
        }
        onPauseOrDispose { Tap.receiver = null }
    }
    val picker = rememberLauncherForActivityResult(OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            app.select(uris)
            if (tab == Tab.SEND) discover(false)
        }
    }
    val pngPicker = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null) app.select(listOf(uri))
    }
    val tap = remember { NfcAdapter.getDefaultAdapter(activity) }
    val tapActive = page == Page.HOME && tab == Tab.SEND && frame == null && incoming == null &&
        discovery.local != null && tap?.isEnabled == true
    val canRead = tapActive && !discovery.receiving && selection.sources.isNotEmpty()
    var tapError by remember { mutableStateOf(false) }
    var tapped by remember(canRead) { mutableStateOf<Peer?>(null) }
    LifecycleResumeEffect(canRead, discovery.local, tapActive) {
        if (tapActive && discovery.receiving) Tap.receiver = discovery.local
        if (canRead) {
            runCatching {
                tap?.enableReaderMode(activity, { tag ->
                    val peer = runCatching { Tap.read(IsoDep.get(tag) ?: error("NFC")) }.getOrNull()
                    app.scope.launch {
                        if (peer != null) app.hub.connect(peer.address, peer.port, peer.fingerprint) {
                            tapped = it
                        } else tapError = true
                    }
                }, NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK, null)
            }.onFailure { tapError = true }
        }
        onPauseOrDispose {
            if (canRead) runCatching { tap?.disableReaderMode(activity) }
            Tap.receiver = null
        }
    }

    PyriteTheme(PyriteStyle.Material3Expressive, dark, options.dynamic) {
        val current = frame
        if (current != null) {
            ProgressScreen(app, current, reduced)
        } else {
            val parent = when (page) {
                Page.HOME -> null
                Page.SETTINGS -> Page.HOME
                else -> Page.SETTINGS
            }
            val back = { page = parent ?: Page.HOME }
            PyriteScreenTransition(targetState = page, direction = { from, to ->
                if (from.ordinal < to.ordinal) PyriteNavigationDirection.Forward else PyriteNavigationDirection.Backward
            }, backTarget = parent, isRoot = parent == null, onBack = back, recordingEnabled = !reduced) { screen ->
                when (screen) {
                    Page.HOME -> Home(app, options, tab, selection, discovery, extract, missing, blocked,
                        canRead && !tapError, openSettings = {
                            app.hub.stop()
                            page = Page.SETTINGS
                        }, onTab = {
                            if (tab != it) {
                                app.hub.stop()
                                missing = false
                                tab = it
                            }
                        }, onExtract = { extract = it; app.clearSelection() },
                        pick = {
                            if (tab == Tab.CONVERT && extract) pngPicker.launch(arrayOf("*/*"))
                            else picker.launch(arrayOf("*/*"))
                        }, convertFiles = ::convert, search = { discover(it) },
                        changeRoute = {
                            app.hub.stop()
                            missing = false
                            app.prefs.update(options.copy(route = it))
                        }, openPermissions = {
                            activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                "package:${activity.packageName}".toUri()))
                        })
                    Page.SETTINGS -> PreferencesScreen(options, app.prefs::update, back) { page = it }
                    Page.PRESETS -> PresetScreen(options, app.prefs::update, back)
                    Page.ABOUT -> About(back)
                }
            }
        }
        incoming?.let { offer ->
            Approval(offer.peer.alias, offer.digits, offer.names, offer.size,
                if (offer.peer.route == Route.LAN) offer.peer.address else null,
                { app.begin(Action.RECEIVE) }, app.hub::dismiss)
        }
        auth?.let { confirmation ->
            Approval(confirmation.device, confirmation.digits, emptyList(), null, null,
                { confirmation.result.complete(true) }, { confirmation.result.complete(false) }, true)
        }
        tapped?.let { peer ->
            SendConfirm(peer, { tapped = null; app.begin(Action.SEND, peer) }, { tapped = null })
        }
        pin?.let { prompt ->
            var value by remember(prompt) { mutableStateOf("") }
            AlertDialog(onDismissRequest = app::cancel, title = { Text("PINを入力") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("${prompt.device} に表示されたPINを入力してください")
                        OutlinedTextField(value, { value = it.filter(Char::isDigit).take(16) },
                            singleLine = true, label = { Text("PIN") }, isError = prompt.incorrect,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                        if (prompt.incorrect) Text("PINが違います", color = MaterialTheme.colorScheme.error)
                    }
                }, confirmButton = {
                    Button({ prompt.result.complete(value) }, enabled = value.isNotEmpty()) { Text("送信") }
                }, dismissButton = { TextButton(app::cancel) { Text("キャンセル") } })
        }
    }
}

@Composable
private fun Approval(alias: String, digits: String?, names: List<String>, size: Long?, address: String?,
    yes: () -> Unit, no: () -> Unit, sending: Boolean = false) {
    AlertDialog(onDismissRequest = no, title = { Text(if (sending) "相手を確認" else "受信しますか？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(alias, style = MaterialTheme.typography.titleLarge)
                if (address != null) Text(address)
                if (digits != null) {
                    Text("相手と同じ番号か確認してください")
                    Text(digits, fontWeight = FontWeight.Bold, fontSize = 36.sp, lineHeight = 44.sp)
                }
                if (names.isNotEmpty()) {
                    names.filterNot(String::isTransferPngName).take(3).forEach {
                        Text(it.displayName(), maxLines = 3)
                    }
                    Text("${names.size}個のファイル ・ ${amount(size ?: 0)}")
                }
            }
        }, confirmButton = { Button(yes) { Text(if (sending) "送信" else "受信") } },
        dismissButton = { TextButton(no) { Text(if (sending) "キャンセル" else "拒否") } })
}
