package jp.linkserver.yajudrop.ui

import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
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
import jp.linkserver.pyrite.about.*
import jp.linkserver.pyrite.dialog.SettingsChoice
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
    quickIssue: String?, access: AccessPrompt?, go: (Page) -> Unit) {
    val resources = LocalResources.current
    var editing by rememberSaveable { mutableStateOf(false) }
    SettingsScreen(stringResource(R.string.settings), navigationIcon = { PyriteBackButton(back, stringResource(R.string.back)) }) {
        SettingsGroup(title = resources.getString(R.string.transfer)) {
            item("alias") { SettingsActionItem(stringResource(R.string.device_name), { editing = true }, summary = options.alias) }
            item("automatic") {
                SettingsSwitchItem(stringResource(R.string.auto_route), options.automatic, { update(options.copy(automatic = it)) },
                    summary = if (options.automatic) stringResource(R.string.auto_route_summary) else stringResource(R.string.manual_route_summary))
            }
            item("plainExternal") {
                SettingsSwitchItem(stringResource(R.string.plain_external), options.plainExternal, { update(options.copy(plainExternal = it)) },
                    summary = stringResource(R.string.plain_external_summary))
            }
            item("cover") {
                SettingsNavigationItem(stringResource(R.string.actor), { go(Page.PRESETS) }, summary = stringResource(options.preset.titleRes),
                    leadingContent = { PresetPreview(options.preset, Modifier.height(44.dp).clip(MaterialTheme.shapes.small)) })
            }
            item("receivedPng") {
                SettingsSwitchItem(stringResource(R.string.save_received_png), options.saveReceivedPng,
                    { update(options.copy(saveReceivedPng = it)) },
                    summary = downloadFolder(true))
            }
            item("dir") { SettingsInfoItem(stringResource(R.string.received_folder), summary = downloadFolder(false)) }
            item("history") { SettingsSwitchItem(stringResource(R.string.record_history), options.history, { update(options.copy(history = it)) }) }
            if (access != null) item("permission") {
                SettingsActionItem(access.label, access.open, summary = access.message)
            } else item("visibility") {
                SettingsInfoItem(stringResource(R.string.nearby_and_quick), summary = quickIssue ?: stringResource(R.string.visibility_summary))
            }
        }
        SettingsGroup(title = resources.getString(R.string.appearance)) {
            item("theme") {
                SettingsRadioGroupItem(stringResource(R.string.theme), Appearance.entries.map { SettingsChoice(it.name, it, stringResource(it.labelRes)) },
                    options.theme, { update(options.copy(theme = it)) })
            }
            if (android.os.Build.VERSION.SDK_INT >= 31) item("color") {
                SettingsSwitchItem(stringResource(R.string.dynamic_color), options.dynamic, { update(options.copy(dynamic = it)) })
            }
            item("motion") {
                SettingsSwitchItem(stringResource(R.string.reduce_motion), options.reduced, { update(options.copy(reduced = it)) })
            }
        }
        SettingsGroup {
            item("about") { SettingsNavigationItem(stringResource(R.string.about_app), { go(Page.ABOUT) },
                summary = BuildConfig.VERSION_NAME, leadingContent = { Icon(Icons.Default.Info, null) }) }
        }
    }
    if (editing) {
        var draft by rememberSaveable { mutableStateOf(options.alias) }
        AlertDialog(onDismissRequest = { editing = false }, title = { Text(stringResource(R.string.device_name)) },
            text = { OutlinedTextField(draft, { draft = it.aliasInput() }, singleLine = true) },
            confirmButton = { TextButton({
                update(options.copy(alias = draft.displayName())); editing = false
            }, enabled = draft.displayName().isNotBlank()) { Text(stringResource(R.string.save)) } },
            dismissButton = { TextButton({ editing = false }) { Text(stringResource(R.string.cancel)) } })
    }
}

@Composable
fun PresetScreen(options: Options, update: (Options) -> Unit, back: () -> Unit) {
    SettingsScreen(stringResource(R.string.actor), navigationIcon = { PyriteBackButton(back, stringResource(R.string.back)) }) {
        SettingsGroup {
            Preset.entries.forEach { preset ->
                item(preset.id) {
                    SettingsActionItem(stringResource(preset.titleRes), { update(options.copy(preset = preset)) },
                        leadingContent = {
                            PresetPreview(preset, Modifier.height(66.dp).clip(MaterialTheme.shapes.small))
                        }, trailingContent = {
                            RadioButton(selected = preset == options.preset, onClick = null)
                        })
                }
            }
        }
    }
}

@Composable
fun About(back: () -> Unit) {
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
            AboutLink("pyrite", stringResource(R.string.project_pyrite), "https://github.com/Link2011-Act2/Pyrite"),
            AboutLink("trickuild", stringResource(R.string.project_trickuild), "https://github.com/Link2011-Act2/Trickuild"),
            AboutLink("localsend", stringResource(R.string.route_lan), "https://localsend.org")
        ), linksTitle = stringResource(R.string.related_projects),
        onLinkClick = { runCatching { handler.openUri(it.url) } }, onVersionClick = { details = true })
    if (details) VersionDetailsDialog(BuildConfig.VERSION_NAME, TrickuildMetadata.CODE_NAME, BuildConfig.VERSION_CODE,
        TrickuildMetadata.BUILD_NUMBER, { details = false })
}

@Composable
fun History(prefs: Preferences) {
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
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item {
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
