package jp.linkserver.yajudrop.ui

import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import jp.linkserver.goldy.GoldyState
import jp.linkserver.pyrite.about.*
import jp.linkserver.pyrite.screen.PyriteBackButton
import jp.linkserver.pyrite.settings.*
import jp.linkserver.yajudrop.*
import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.data.*
import jp.linkserver.yajudrop.session.*
import jp.linkserver.yajudrop.transfer.displayName
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable
fun PreferencesScreen(options: Options, update: (Options) -> Unit, back: () -> Unit,
    access: AccessPrompt?, calibrate: (() -> Unit)?, about: () -> Unit) {
    val resources = LocalResources.current
    var editing by rememberSaveable { mutableStateOf(false) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    fun label(value: QuickBackend) = resources.getString(when (value) {
        QuickBackend.AUTO -> R.string.quick_auto
        QuickBackend.GOOGLE -> R.string.quick_google
        QuickBackend.INDEPENDENT -> R.string.quick_independent
    })
    SettingsScreen(stringResource(R.string.settings), navigationIcon = { PyriteBackButton(back, stringResource(R.string.back)) }) {
        SettingsGroup(title = resources.getString(R.string.transfer)) {
            item("alias") { SettingsActionItem(stringResource(R.string.device_name), { editing = true }, summary = options.alias) }
            item("quickBackend") {
                SettingsActionItem(stringResource(R.string.quick_backend), { choosing = true },
                    summary = label(options.quickBackend))
            }
            item("plainExternal") {
                SettingsSwitchItem(stringResource(R.string.plain_external), options.plainExternal, { update(options.copy(plainExternal = it)) },
                    summary = stringResource(R.string.plain_external_summary))
            }
            item("receivedPng") {
                SettingsSwitchItem(stringResource(R.string.save_received_png), options.saveReceivedPng,
                    { update(options.copy(saveReceivedPng = it)) },
                    summary = downloadFolder(true))
            }
            item("history") { HistorySwitch(options, update) }
            if (access != null) item("permission") {
                SettingsActionItem(access.label, access.open, summary = access.message)
            }
        }
        SettingsGroup {
            item("developerMode") {
                SettingsSwitchItem(stringResource(R.string.developer_mode), options.developerMode,
                    { update(options.copy(developerMode = it)) },
                    summary = stringResource(R.string.developer_mode_summary))
            }
            if (calibrate != null) item("speakerSync") {
                SettingsNavigationItem(stringResource(R.string.calibration), calibrate,
                    summary = stringResource(R.string.calibration_hint),
                    leadingContent = { SoundWave(Modifier.size(24.dp)) })
            }
            item("about") { SettingsNavigationItem(stringResource(R.string.about_app), about,
                summary = BuildConfig.VERSION_NAME, leadingContent = { Icon(Icons.Default.Info, null) }) }
        }
    }
    if (editing) DeviceNameDialog(options.alias, { editing = false }) { update(options.copy(alias = it)) }
    if (choosing) AlertDialog(onDismissRequest = { choosing = false },
        title = { Text(stringResource(R.string.quick_backend)) },
        text = {
            Column(Modifier.selectableGroup()) {
                for (backend in QuickBackend.entries) {
                    val selected = backend == options.quickBackend
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, role = Role.RadioButton) {
                        choosing = false
                        update(options.copy(quickBackend = backend))
                    }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected, onClick = null)
                        Text(label(backend), Modifier.padding(start = 12.dp))
                    }
                }
            }
        },
        confirmButton = { TextButton({ choosing = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun DeviceNameDialog(alias: String, dismiss: () -> Unit, save: (String) -> Unit) {
    var draft by rememberSaveable { mutableStateOf(alias) }
    val name = draft.displayName()
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.device_name)) },
        text = { OutlinedTextField(draft, { draft = it.aliasInput() }, singleLine = true) },
        confirmButton = { TextButton({
            save(name)
            dismiss()
        }, enabled = name.isNotBlank()) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(dismiss) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun HistorySwitch(options: Options, update: (Options) -> Unit) {
    SettingsSwitchItem(stringResource(R.string.record_history), options.history, { update(options.copy(history = it)) })
}

@Composable
fun About(back: () -> Unit, updates: GoldyState, hasSavedUpdate: Boolean,
    check: () -> Unit, openUpdate: () -> Unit, openLicenses: () -> Unit) {
    val handler = LocalUriHandler.current
    var details by rememberSaveable { mutableStateOf(false) }
    val version = BuildConfig.VERSION_NAME
    val channel = version.substringAfter('-', "Stable")
    val label = when (channel) {
        "IntDev" -> stringResource(R.string.channel_internal)
        "Beta" -> stringResource(R.string.channel_beta)
        "PreRelease" -> stringResource(R.string.channel_prerelease)
        "Stable", "Release" -> stringResource(R.string.channel_stable)
        else -> channel
    }
    AboutScreen(info = AboutInfo(stringResource(R.string.app_name), stringResource(R.string.about_version, label, version, BuildConfig.VERSION_CODE.toString())),
        title = stringResource(R.string.about_app), navigationIcon = { PyriteBackButton(back, stringResource(R.string.back)) },
        icon = {
            val context = LocalContext.current
            val size = with(LocalDensity.current) { 92.dp.roundToPx() }
            val icon = remember(context, size) {
                context.applicationInfo.loadIcon(context.packageManager).toBitmap(size, size).asImageBitmap()
            }
            Image(icon, contentDescription = null, modifier = Modifier.fillMaxSize())
        },
        overview = AboutOverviewContent(
            channel = AboutDetail(stringResource(R.string.channel), channel),
            build = AboutDetail(stringResource(R.string.build_number), TrickuildMetadata.BUILD_NUMBER),
            version = AboutDetail(stringResource(R.string.version), stringResource(R.string.version_name, version.substringBefore('-')))),
        links = listOf(
            AboutLink("localsend", stringResource(R.string.route_lan), "https://localsend.org")
        ), linksTitle = stringResource(R.string.related_projects),
        onLinkClick = { runCatching { handler.openUri(it.url) } }, onVersionClick = { details = true }) {
        UpdateSection(updates, hasSavedUpdate, check, openUpdate)
        AboutActionGroup(
            actions = listOf(AboutAction("licenses", stringResource(R.string.about_oss_title),
                stringResource(R.string.about_oss_help), stringResource(R.string.about_oss_open))),
            onAction = { openLicenses() },
            title = stringResource(R.string.about_information_title)
        )
    }
    if (details) VersionDetailsDialog(BuildConfig.VERSION_NAME, TrickuildMetadata.CODE_NAME, BuildConfig.VERSION_CODE,
        TrickuildMetadata.BUILD_NUMBER, { details = false })
}

@Composable
fun History(prefs: Preferences, options: Options) {
    Column(Modifier.widthIn(max = 1140.dp).fillMaxSize()) {
        Surface(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainer) {
            HistorySwitch(options, prefs::update)
        }
        HistoryEntries(prefs)
    }
}

@Composable
private fun HistoryEntries(prefs: Preferences) {
    var opening by remember { mutableStateOf<List<Saved>>(emptyList()) }
    if (opening.isNotEmpty()) OpenSaved(opening) { opening = emptyList() }
    val list by prefs.records.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    if (list.isEmpty()) {
        Column(Modifier.fillMaxSize().padding(30.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            Glyph(Symbol.HISTORY, Modifier.size(68.dp), MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(20.dp))
            Text(stringResource(R.string.empty_history), style = MaterialTheme.typography.titleLarge)
        }
    } else {
        val locale = LocalConfiguration.current.locales[0]
        val dates = remember(locale) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale) }
        LazyVerticalGrid(columns = GridCells.Adaptive(384.dp), modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton({ prefs.record(null) }) { Text(stringResource(R.string.clear_history)) }
                }
            }
            items(list) { row ->
                ListItem(
                    modifier = Modifier.clip(MaterialTheme.shapes.medium).then(if (row.saved.isEmpty()) Modifier
                        else Modifier.clickable(onClickLabel = stringResource(R.string.open_file)) { opening = row.saved }),
                    colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                    content = {
                        Text(fileSummary(row.title, row.count),
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    },
                    overlineContent = {
                        Text(listOfNotNull(stringResource(row.action.labelRes), row.peer, row.route?.let { stringResource(it.titleRes) })
                            .joinToString(stringResource(R.string.history_separator)),
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    },
                    supportingContent = { Text(dates.format(Date(row.time))) },
                    leadingContent = { Glyph(when (row.action) {
                        Action.ENCODE, Action.EXTRACT -> Symbol.CONVERT
                        Action.SEND -> Symbol.DROP
                        Action.RECEIVE -> Symbol.DOWNLOAD
                    }, tint = MaterialTheme.colorScheme.primary) },
                    trailingContent = {
                        if (row.saved.isNotEmpty()) IconButton({ scope.launch { context.share(row.saved) } }) {
                            val shareLabel = stringResource(R.string.share_file)
                            Box(Modifier.semantics { contentDescription = shareLabel }) { Glyph(Symbol.SHARE) }
                        }
                    })
            }
        }
    }
}
