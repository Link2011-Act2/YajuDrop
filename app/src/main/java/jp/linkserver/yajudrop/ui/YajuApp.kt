package jp.linkserver.yajudrop.ui

import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.annotation.StringRes
import android.Manifest.permission.*
import android.animation.ValueAnimator
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.drawWithContent
import jp.linkserver.yajudrop.BuildConfig
import jp.linkserver.yajudrop.transfer.quickshare.linkTrace
import jp.linkserver.yajudrop.transfer.quickshare.OpenYjtnpTransport
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.*
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import jp.linkserver.goldy.compose.UpdateCheckDialog
import jp.linkserver.goldy.compose.UpdateNotificationBanner
import jp.linkserver.goldy.compose.UpdateNotificationIcon
import jp.linkserver.pyrite.screen.*
import jp.linkserver.pyrite.theme.*
import jp.linkserver.yajudrop.*
import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.data.displayFileName
import jp.linkserver.yajudrop.session.*
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.tap.Tap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import jp.linkserver.yajudrop.transfer.lan.androidIdentity

enum class Page { HOME, SETTINGS, CALIBRATION, ABOUT, UPDATES, LICENSES }
class AccessPrompt(val message: String, val label: String, val open: () -> Unit)
enum class Tab(@get:StringRes val labelRes: Int, val symbol: Symbol) {
    SEND(R.string.transfer, Symbol.YAJUDROP), CONVERT(R.string.convert, Symbol.CONVERT), HISTORY(R.string.history, Symbol.HISTORY)
}

private fun permissions(route: Route) = buildList {
    if (Build.VERSION.SDK_INT >= 37) add(ACCESS_LOCAL_NETWORK)
    if (route != Route.LAN) {
        if (Build.VERSION.SDK_INT >= 31) addAll(listOf(BLUETOOTH_ADVERTISE, BLUETOOTH_CONNECT, BLUETOOTH_SCAN))
        if (Build.VERSION.SDK_INT >= 33) add(NEARBY_WIFI_DEVICES)
        else addAll(listOf(ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION, READ_EXTERNAL_STORAGE))
    }
}

private fun List<String>.needsLocation() = ACCESS_FINE_LOCATION in this || ACCESS_COARSE_LOCATION in this

private fun accessMessage(activity: MainActivity, missing: List<String>, sendRoute: Route?): String? {
    if (missing.isEmpty() || sendRoute != null && permissions(sendRoute).none { it in missing }) return null
    if (missing.needsLocation()) return activity.getString(R.string.permission_location)
    val subject = sendRoute?.let { activity.getString(it.titleRes) } ?: when {
        permissions(Route.LAN).any { it in missing } -> activity.getString(R.string.permission_transfer)
        else -> activity.getString(R.string.permission_nearby)
    }
    return when {
        READ_EXTERNAL_STORAGE in missing -> activity.getString(R.string.permission_storage, subject)
        else -> activity.getString(R.string.permission_devices, subject)
    }
}

private fun bluetoothOff(activity: MainActivity): Boolean {
    if (Build.VERSION.SDK_INT >= 31 &&
        activity.checkSelfPermission(BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return false
    return try {
        activity.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == false
    } catch (_: SecurityException) {
        false // A concurrent permission change is handled by the normal permissions flow.
    }
}

private fun quickShareIssue(activity: MainActivity): String? {
    val manager = activity.packageManager
    if (!manager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH) &&
        !manager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) return activity.getString(R.string.bluetooth_required)
    return null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun YajuApp(app: YajuDrop, activity: MainActivity) {
    val options by app.prefs.options.collectAsStateWithLifecycle()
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
    val asked = remember(activity) { activity.getPreferences(0) }
    var setup by remember(activity) {
        @Suppress("DEPRECATION")
        val info = activity.packageManager.getPackageInfo(activity.packageName, 0)
        mutableStateOf(info.firstInstallTime == info.lastUpdateTime && !asked.getBoolean("setupComplete", false))
    }
    if (setup) {
        PyriteTheme(PyriteStyle.Material3Expressive, dark, options.dynamic) {
            FirstRun {
                asked.edit { putBoolean("setupComplete", true) }
                setup = false
            }
        }
        return
    }
    val frame by app.frame.collectAsStateWithLifecycle()
    val lan by app.hub.lanState.collectAsStateWithLifecycle()
    val nearby by app.hub.nearbyState.collectAsStateWithLifecycle()
    val quick by app.hub.quickState.collectAsStateWithLifecycle()
    val incoming by app.hub.incoming.collectAsStateWithLifecycle()
    val pin by app.pin.collectAsStateWithLifecycle()
    val selection by app.files.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableStateOf(Page.HOME) }
    val updates = activity.updates
    val updateState by updates.state.collectAsStateWithLifecycle()
    var showUpdatePrompt by rememberSaveable { mutableStateOf(false) }

    fun openUpdates() {
        showUpdatePrompt = false
        updates.hideBanner()
        page = Page.UPDATES
    }

    fun showUpdate() {
        updates.hideBanner()
        showUpdatePrompt = true
    }

    var tab by rememberSaveable { mutableStateOf(Tab.SEND) }
    var extract by rememberSaveable { mutableStateOf(false) }
    var missing by remember { mutableStateOf(emptyList<String>()) }
    var blocked by remember { mutableStateOf(false) }
    val searching = page == Page.HOME && tab == Tab.SEND && frame == null && selection.sources.isNotEmpty()
    val searchRoutes = when {
        !searching -> emptySet()
        options.automatic -> Route.entries.toSet()
        else -> setOf(options.route)
    }
    val idle = frame?.phase?.ended != false
    val reduced = options.reduced || !ValueAnimator.areAnimatorsEnabled()
    val logo by app.logo.collectAsStateWithLifecycle()
    val seekLogo = page == Page.HOME && tab == Tab.SEND &&
        frame == null && selection.sources.isEmpty() && incoming == null
    val calibrationUnlocked by app.prefs.calibrationUnlocked.collectAsStateWithLifecycle()
    var calibration by remember { mutableStateOf<CalibrationRequest?>(null) }
    val dismissedInvites = remember { linkedSetOf<Int>() }
    val calibrationPage = page == Page.CALIBRATION && frame == null && incoming == null
    val listenRoutes = if (seekLogo || calibrationPage || calibration != null) setOf(Route.NEARBY) else searchRoutes
    LaunchedEffect(seekLogo, reduced, nearby.peers.isNotEmpty()) {
        if (seekLogo && !reduced && !logo.synced && nearby.peers.any { it.direct }) {
            val fix = withContext(Dispatchers.IO) {
                // This clock reads Android's cached time fix and makes no network request.
                val reference = if (Build.VERSION.SDK_INT >= 33) runCatching {
                    android.os.SystemClock.currentNetworkTimeClock().millis()
                }.getOrNull() else null
                logo.align(android.os.SystemClock.elapsedRealtime(), reference ?: System.currentTimeMillis())
            }
            app.logo.compareAndSet(logo, fix)
        }
    }

    val requirements = remember { Route.entries.associateWith(::permissions) }
    var issue by remember { mutableStateOf<String?>(null) }
    var needsBluetooth by remember { mutableStateOf(false) }
    fun openPermissions() {
        activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            "package:${activity.packageName}".toUri()))
    }
    fun syncReceivers(refresh: Boolean = false) {
        if (!app.visible || app.active) return
        missing = requirements.filterKeys { it == Route.LAN || issue == null }.values.flatten().distinct().filter {
            activity.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        blocked = missing.any { asked.getBoolean("asked.$it", false) && !activity.shouldShowRequestPermissionRationale(it) }
        needsBluetooth = issue == null && bluetoothOff(activity)
        val allowed = requirements.filter { (route, required) ->
            required.none { it in missing } && (route == Route.LAN || issue == null && !needsBluetooth)
        }.keys
        app.hub.listen(allowed, listenRoutes, refresh)
    }
    val permission = rememberLauncherForActivityResult(RequestMultiplePermissions()) { syncReceivers() }
    fun requestAccess() {
        if (missing.isEmpty()) return
        asked.edit { missing.forEach { putBoolean("asked.$it", true) } }
        val request = missing.toMutableSet()
        if (ACCESS_FINE_LOCATION in request) request.add(ACCESS_COARSE_LOCATION)
        permission.launch(request.toTypedArray())
    }
    val notify = rememberLauncherForActivityResult(RequestPermission()) {}
    val enableBluetooth = rememberLauncherForActivityResult(StartActivityForResult()) { syncReceivers() }
    fun prompt(route: Route?): AccessPrompt? {
        accessMessage(activity, missing, route)?.let { message ->
            return if (blocked) AccessPrompt(message, activity.getString(R.string.open_settings), ::openPermissions)
            else AccessPrompt(message, activity.getString(R.string.grant_access), ::requestAccess)
        }
        if (!needsBluetooth || route == Route.LAN) return null
        return AccessPrompt(activity.getString(R.string.bluetooth_explanation), activity.getString(R.string.enable_bluetooth)) {
            try {
                enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (_: ActivityNotFoundException) {
                activity.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            } catch (_: SecurityException) {
                syncReceivers()
            }
        }
    }
    // In multi-resume Android need not resume us again when the other pane
    // closes. Re-evaluate a failed listener without disturbing a healthy one.
    DisposableEffect(activity, idle, listenRoutes) {
        val listener = androidx.core.util.Consumer<androidx.core.app.MultiWindowModeChangedInfo> { mode ->
            if (!mode.isInMultiWindowMode && idle) {
                if (app.hub.quickState.value.ready) app.hub.restoreShareListener() else syncReceivers()
            }
        }
        activity.addOnMultiWindowModeChangedListener(listener)
        onDispose { activity.removeOnMultiWindowModeChangedListener(listener) }
    }
    LifecycleResumeEffect(listenRoutes, options.alias to options.quickBackendForTest, idle to page) {
        issue = quickShareIssue(activity)
        if (idle) {
            syncReceivers()
            // Let users read the location explanation before opening Android's permission dialog.
            if (!missing.needsLocation() && missing.any { !asked.getBoolean("asked.$it", false) }) requestAccess()
        } else if (Build.VERSION.SDK_INT >= 33 && activity.checkSelfPermission(POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !asked.getBoolean("askedNotification", false)) {
            asked.edit { putBoolean("askedNotification", true) }
            notify.launch(POST_NOTIFICATIONS)
        }
        // Quick settings can change without recreating the Activity. Use the broadcast
        // as a hint only and always re-read the adapter, never trust its extras.
        val watcher = if (idle && issue == null) {
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (needsBluetooth != bluetoothOff(activity)) syncReceivers()
                }
            }.also {
                ContextCompat.registerReceiver(activity, it, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                    ContextCompat.RECEIVER_EXPORTED)
            }
        } else null
        onPauseOrDispose { watcher?.let(activity::unregisterReceiver) }
    }
    var choosing by rememberSaveable { mutableStateOf(false) }
    val mediaPicker = rememberLauncherForActivityResult(PickMultipleVisualMedia()) { uris ->
        if (uris.isNotEmpty()) app.select(uris)
    }
    val picker = rememberLauncherForActivityResult(OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) app.select(uris)
    }
    val pngPicker = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null) app.select(listOf(uri))
    }
    val tap = remember { NfcAdapter.getDefaultAdapter(activity) }
    val tapActive = page == Page.HOME && frame == null && incoming == null && tap?.isEnabled == true
    val nearbyId = if (nearby.ready) (app.hub.connection(Route.NEARBY) as? OpenYjtnpTransport)?.id else null
    val readNearby = Route.NEARBY in searchRoutes && nearbyId != null
    val readLan = Route.LAN in searchRoutes && lan.local != null
    val canRead = tapActive && (readNearby || readLan)
    var tapError by remember(canRead) { mutableStateOf(false) }
    val listen = tapActive && !searching && selection.sources.isEmpty() && !choosing
    val target by produceState<Tap.Target?>(null, listen, lan.local, nearbyId) {
        value = null
        if (listen) {
            val local = lan.local
            val fingerprint = local?.fingerprint ?: if (nearbyId != null) withContext(Dispatchers.IO) {
                runCatching { androidIdentity().fingerprint }.getOrNull()
            } else null
            if (fingerprint != null) value = Tap.Target(local, nearbyId, fingerprint)
        }
    }
    if (activity.openUpdate.value && frame == null && incoming == null) LaunchedEffect(Unit) {
        activity.openUpdate.value = false
        choosing = false
        openUpdates()
    }
    if (activity.openSend.value) LaunchedEffect(Unit) {
        showUpdatePrompt = false
        page = Page.HOME
        tab = Tab.SEND
        extract = false
        choosing = false
        activity.openSend.value = false
    }
    LifecycleResumeEffect(canRead, readNearby to readLan, target to selection.sources) {
        val session = SupervisorJob(app.scope.coroutineContext[Job])
        if (listen) Tap.listen(target)
        if (canRead) {
            runCatching {
                tap?.enableReaderMode(activity, { tag ->
                    val result = runCatching { Tap.read(IsoDep.get(tag) ?: error("NFC")) }.getOrNull()
                    CoroutineScope(app.scope.coroutineContext + session).launch {
                        val radio = if (readNearby && result?.nearbyId != null) {
                            withTimeoutOrNull(3500) {
                                val found = app.hub.nearbyState.first { result.nearby(it.peers) != null }
                                result.nearby(found.peers)
                            }
                        } else null
                        val endpoint = result?.lan
                        if (radio != null) app.begin(Action.SEND, radio)
                        else if (readLan && endpoint != null) {
                            app.hub.connect(endpoint.address, endpoint.port, endpoint.fingerprint) {
                                if (session.isActive) app.begin(Action.SEND, it)
                            }
                        } else tapError = true
                    }
                }, NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK, null)
            }.onFailure { tapError = true }
        }
        onPauseOrDispose {
            session.cancel()
            if (canRead) runCatching { tap?.disableReaderMode(activity) }
            Tap.listen(null)
        }
    }

    PyriteTheme(PyriteStyle.Material3Expressive, dark, options.dynamic) {
        if (choosing && frame == null && incoming == null) {
            ModalBottomSheet(onDismissRequest = { choosing = false }) {
                @Composable
                fun choice(label: String, icon: Symbol, action: () -> Unit) {
                    Row(Modifier.fillMaxWidth().clickable {
                        choosing = false
                        action()
                    }.padding(horizontal = 24.dp, vertical = 18.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Glyph(icon, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(20.dp))
                        Text(label, style = MaterialTheme.typography.titleMedium)
                    }
                }
                choice(stringResource(R.string.choose_media), Symbol.MEDIA) {
                    mediaPicker.launch(androidx.activity.result.PickVisualMediaRequest())
                }
                choice(stringResource(R.string.choose_file), Symbol.FILE) { picker.launch(arrayOf("*/*")) }
                choice(stringResource(R.string.paste_clipboard), Symbol.PASTE) {
                    app.paste(runCatching {
                        activity.getSystemService(android.content.ClipboardManager::class.java).primaryClip
                    }.getOrNull())
                }
                Spacer(Modifier.height(12.dp))
            }
        }
        val current = frame
        if (current != null) {
            ProgressScreen(app, current, reduced, options.developerMode)
        } else {
            val parent = when (page) {
                Page.HOME -> null
                Page.SETTINGS, Page.UPDATES -> Page.HOME
                Page.CALIBRATION, Page.ABOUT -> Page.SETTINGS
                Page.LICENSES -> Page.ABOUT
            }
            val back = { page = parent ?: Page.HOME }
            PyriteScreenTransition(targetState = page, direction = { from, to ->
                if (from.ordinal < to.ordinal) PyriteNavigationDirection.Forward else PyriteNavigationDirection.Backward
            }, backTarget = parent, isRoot = parent == null, onBack = back, recordingEnabled = !reduced) { screen ->
                when (screen) {
                    Page.HOME -> Home(app, options, tab, selection, lan,
                        if (issue == null && !needsBluetooth) quick else Discovery(Route.QUICK_SHARE,
                            warning = issue ?: stringResource(R.string.bluetooth_off), retryable = false),
                        if (issue == null && !needsBluetooth) nearby else Discovery(Route.NEARBY,
                            warning = issue ?: stringResource(R.string.bluetooth_off), retryable = false), extract, prompt(searchRoutes.singleOrNull()),
                        canRead && !tapError, reduced,
                        updateAction = {
                            UpdateNotificationIcon(updateState, { showUpdate() }, strings = goldyNotificationStrings())
                        }, openSettings = { page = Page.SETTINGS },
                        onTab = { tab = it }, onExtract = { extract = it; app.clearSelection() },
                        pick = {
                            if (tab == Tab.CONVERT && extract) pngPicker.launch(arrayOf("*/*"))
                            else choosing = true
                        }, convertFiles = { app.begin(if (extract) Action.EXTRACT else Action.ENCODE) },
                        search = { syncReceivers(refresh = true) }, changeRoute = { app.prefs.update(options.copy(route = it)) })
                    Page.SETTINGS -> PreferencesScreen(options, app.prefs::update, back,
                        prompt(Route.QUICK_SHARE), calibrate = if (calibrationUnlocked) {
                            { page = Page.CALIBRATION }
                        } else null) { page = Page.ABOUT }
                    Page.CALIBRATION -> {
                        val correction by app.prefs.speakerCorrection.collectAsStateWithLifecycle()
                        val report by app.prefs.lastCalibration.collectAsStateWithLifecycle()
                        CalibrationScreen(correction, report, back, app.prefs::resetSpeakerCorrection) { advanced ->
                            calibration = CalibrationRequest(advanced = advanced)
                        }
                    }
                    Page.UPDATES -> Updates(updateState.availableUpdate, activity.updateDownload,
                        foreground = page == Page.UPDATES && incoming == null, back = back)
                    Page.LICENSES -> OssLicensesScreen(back)
                    Page.ABOUT -> {
                        val saved by activity.updateDownload.state.collectAsStateWithLifecycle()
                        About(back, updateState, saved.hasTransfer || saved.restoring, { updates.check() }, ::openUpdates) {
                            page = Page.LICENSES
                        }
                    }
                }
            }
        }
        if (current == null && page == Page.HOME && incoming == null && !choosing) {
            val labels = goldyNotificationStrings()
            if (showUpdatePrompt) {
                UpdateCheckDialog(updateState, { updates.check() }, { openUpdates() },
                    { tag -> updates.ignoreVersion(tag); showUpdatePrompt = false },
                    { showUpdatePrompt = false }, strings = labels)
            }
            Box(Modifier.fillMaxWidth()) {
                UpdateNotificationBanner(
                    updateState.copy(showBanner = updateState.showBanner && !showUpdatePrompt),
                    { showUpdate() }, updates::hideBanner,
                    Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
                    strings = labels
                )
            }
        }
        val request = calibration
        if (request != null) {
            val onScreen = calibrationPage || request.invitedBy != null && seekLogo
            if (current == null && incoming == null && onScreen) {
                CalibrationDialog(app, activity, request, prompt(Route.NEARBY), issue ?: nearby.warning, nearby.ready) {
                    calibration = null
                }
            } else LaunchedEffect(request) { calibration = null }
        } else if (calibrationUnlocked && (seekLogo || calibrationPage) && nearby.ready && !selection.loading && !choosing &&
            !showUpdatePrompt && pin == null && !needsBluetooth && issue == null) {
            (app.hub.connection(Route.NEARBY) as? OpenYjtnpTransport)?.let { link ->
                CalibrationInvitations(link.calibration, dismissedInvites) { calibration = it }
            }
        }
        // Keep the offer pending until the previous message has been copied or closed.
        incoming?.takeUnless { current?.awaitingCopy == true }?.let { offer ->
            key(offer) {
                Approval(offer.peer.alias, offer.digits, offer.names, offer.size, stringResource(offer.peer.labelRes),
                    { app.accept(offer) }, { app.hub.dismiss(offer) }, clipboard = offer.clipboard, yaju = offer.peer.yaju,
                    originalNames = offer.originalNames, verification = offer.verification)
            }
        }
        pin?.let { prompt ->
            var value by remember(prompt) { mutableStateOf("") }
            AlertDialog(onDismissRequest = app::cancel, title = { Text(stringResource(R.string.enter_pin)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.pin_prompt, prompt.device))
                        OutlinedTextField(value, { value = it.filter(Char::isDigit).take(16) },
                            singleLine = true, label = { Text(stringResource(R.string.pin)) }, isError = prompt.incorrect,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                        if (prompt.incorrect) Text(stringResource(R.string.pin_incorrect), color = MaterialTheme.colorScheme.error)
                    }
                }, confirmButton = {
                    Button({ prompt.result.complete(value) }, enabled = value.isNotEmpty()) { Text(stringResource(R.string.send)) }
                }, dismissButton = { TextButton(app::cancel) { Text(stringResource(R.string.cancel)) } })
        }
    }
}

@Composable
internal fun Approval(alias: String, digits: String?, names: List<String>, size: Long?, source: String?,
    yes: () -> Unit, no: () -> Unit, clipboard: Boolean = false, yaju: Boolean = false,
    originalNames: List<String> = emptyList(), verification: String? = null) {
    var details by remember { mutableStateOf(false) }
    val hasDetails = clipboard || names.isNotEmpty() || size != null
    AlertDialog(onDismissRequest = no, title = {
        Row(
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            DeviceGlyph(yaju)
            Column(Modifier.weight(1f)) {
                Text(alias.ifEmpty { stringResource(R.string.device_unnamed) }, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleLarge)
                if (source != null) Text(source, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (hasDetails) IconButton({ details = !details }) {
                Icon(Icons.Default.Info, if (details) stringResource(R.string.hide_details) else stringResource(R.string.incoming_details))
            }
        }
    }, text = if (digits == null && !details && verification == null) null else {
        {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (digits != null) {
                    Text(stringResource(R.string.compare_pin))
                    val trace = if (BuildConfig.DEBUG) remember(digits) {
                        var first = true
                        Modifier.drawWithContent {
                            drawContent()
                            if (first) {
                                first = false
                                linkTrace { "PIN drawn sending=false" }
                            }
                        }
                    } else Modifier
                    Text(digits, modifier = trace, fontWeight = FontWeight.Bold, fontSize = 36.sp, lineHeight = 44.sp)
                }
                if (verification != null) VerifyDevice(verification)
                if (details && clipboard) {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Glyph(Symbol.PASTE)
                        Text(stringResource(R.string.clipboard), Modifier.weight(1f))
                        size?.let { Text(amount(it)) }
                    }
                } else if (details && originalNames.isNotEmpty()) {
                    val count = pluralStringResource(R.plurals.file_count, originalNames.size, originalNames.size)
                    Text(if (size == null) count else stringResource(R.string.with_size, count, amount(size)))
                    remember(originalNames) { originalNames.map { it.displayFileName() } }.forEach { Text(it) }
                } else if (details && yaju && names.singleOrNull()?.isTransferPngName() == true) {
                    // Legacy bundles have no reliable count until the PNG arrives.
                    size?.let { Text(amount(it)) }
                } else if (details) {
                    val files = remember(names) { names.filterNot(String::isTransferPngName).map { it.displayFileName() } }
                    var expanded by remember(names) { mutableStateOf(false) }
                    val count = pluralStringResource(R.plurals.file_count, names.size, names.size)
                    Text(if (size == null) count else stringResource(R.string.with_size, count, amount(size)))
                    (if (expanded) files else files.take(3)).forEach {
                        Text(it, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    }
                    if (files.size > 3) {
                        TextButton({ expanded = !expanded }) {
                            Text(if (expanded) stringResource(R.string.collapse) else pluralStringResource(R.plurals.more_files, files.size - 3, files.size - 3))
                        }
                    }
                }
            }
        }
    }, confirmButton = {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FilledTonalButton(no, Modifier.weight(1f)) { Text(stringResource(R.string.reject)) }
            Button(yes, Modifier.weight(1f)) { Text(stringResource(R.string.receive)) }
        }
    })
}
