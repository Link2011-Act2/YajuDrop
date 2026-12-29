package jp.linkserver.yajudrop.ui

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
import jp.linkserver.yajudrop.data.*
import jp.linkserver.yajudrop.session.*
import jp.linkserver.yajudrop.transfer.displayName
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable
fun PreferencesScreen(options: Options, update: (Options) -> Unit, back: () -> Unit,
    quickIssue: String?, accessMessage: String?, blocked: Boolean, requestAccess: () -> Unit, go: (Page) -> Unit) {
    var editing by rememberSaveable { mutableStateOf(false) }
    SettingsScreen("設定", navigationIcon = { PyriteBackButton(back, "戻る") }) {
        SettingsGroup(title = "転送") {
            item("alias") { SettingsActionItem("端末名", { editing = true }, summary = options.alias) }
            item("cover") {
                SettingsNavigationItem("表紙", { go(Page.PRESETS) }, summary = options.preset.title,
                    leadingContent = { PresetPreview(options.preset, Modifier.height(44.dp).clip(MaterialTheme.shapes.small)) })
            }
            item("png") {
                SettingsSwitchItem("転送したPNGも保存", options.retainPng, { update(options.copy(retainPng = it)) },
                    summary = "Download/YajuDrop/Encoded")
            }
            item("dir") { SettingsInfoItem("受信ファイルの保存先", summary = "Download/YajuDrop/Received") }
            item("history") { SettingsSwitchItem("履歴を残す", options.history, { update(options.copy(history = it)) }) }
        }
        SettingsGroup(title = "実験的な機能") {
            item("quick") {
                SettingsSwitchItem("Quick Share互換", options.quickShare, { update(options.copy(quickShare = it)) },
                    summary = quickIssue ?: "Quick Share互換モードを有効にします",
                    enabled = options.quickShare || quickIssue == null)
            }
            if (quickIssue == null && options.quickShare) {
                if (accessMessage != null) item("permission") {
                    SettingsActionItem(if (blocked) "設定を開く" else "アクセスを許可", requestAccess,
                        summary = accessMessage)
                } else item("visibility") {
                    SettingsInfoItem("アプリを開いている間は、付近の人に端末名が表示されます。転送時はWi-Fiが一時的に切り替わることがあります。")
                }
            }
        }
        SettingsGroup(title = "外観") {
            item("theme") {
                SettingsRadioGroupItem("テーマ", Appearance.entries.map { SettingsChoice(it.name, it, it.label) },
                    options.theme, { update(options.copy(theme = it)) })
            }
            if (android.os.Build.VERSION.SDK_INT >= 31) item("color") {
                SettingsSwitchItem("ダイナミックカラー", options.dynamic, { update(options.copy(dynamic = it)) })
            }
            item("motion") {
                SettingsSwitchItem("動きを減らす", options.reduced, { update(options.copy(reduced = it)) })
            }
        }
        SettingsGroup {
            item("about") { SettingsNavigationItem("YajuDropについて", { go(Page.ABOUT) },
                summary = BuildConfig.VERSION_NAME, leadingContent = { Icon(Icons.Default.Info, null) }) }
        }
    }
    if (editing) {
        var draft by rememberSaveable { mutableStateOf(options.alias) }
        AlertDialog(onDismissRequest = { editing = false }, title = { Text("端末名") },
            text = { OutlinedTextField(draft, { draft = it.aliasInput() }, singleLine = true) },
            confirmButton = { TextButton({
                update(options.copy(alias = draft.displayName())); editing = false
            }, enabled = draft.isNotBlank()) { Text("保存") } },
            dismissButton = { TextButton({ editing = false }) { Text("キャンセル") } })
    }
}

@Composable
fun PresetScreen(options: Options, update: (Options) -> Unit, back: () -> Unit) {
    SettingsScreen("表紙", navigationIcon = { PyriteBackButton(back, "戻る") }) {
        SettingsGroup {
            Preset.entries.forEach { preset ->
                item(preset.id) {
                    SettingsActionItem(preset.title, { update(options.copy(preset = preset)) },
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
    AboutScreen(info = AboutInfo("YajuDrop", BuildConfig.VERSION_NAME, "ファイルを1枚のPNGにまとめて、近くの端末へ。"),
        title = "YajuDropについて", navigationIcon = { PyriteBackButton(back, "戻る") },
        icon = { Glyph(Symbol.DROP, Modifier.size(54.dp)) },
        overview = AboutOverviewContent(
            channel = AboutDetail("コードネーム", TrickuildMetadata.CODE_NAME),
            build = AboutDetail("ビルド", TrickuildMetadata.BUILD_NUMBER),
            version = AboutDetail("バージョン", BuildConfig.VERSION_NAME)),
        links = listOf(
            AboutLink("pyrite", "Project Pyrite", "https://github.com/Link2011-Act2/Pyrite"),
            AboutLink("trickuild", "Trickuild", "https://github.com/Link2011-Act2/Trickuild"),
            AboutLink("localsend", "LocalSend", "https://localsend.org")
        ), linksTitle = "関連プロジェクト",
        onLinkClick = { runCatching { handler.openUri(it.url) } }, onVersionClick = { details = true }) {
        Hint("PNGへの格納は暗号化ではありません。共有するときは画像を加工せず、ファイルのまま送ってください。")
    }
    if (details) VersionDetailsDialog(BuildConfig.VERSION_NAME, TrickuildMetadata.CODE_NAME, BuildConfig.VERSION_CODE,
        TrickuildMetadata.BUILD_NUMBER, { details = false })
}

@Composable
fun History(prefs: Preferences) {
    val list by prefs.records.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    if (list.isEmpty()) {
        Column(Modifier.fillMaxSize().padding(30.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            Glyph(Symbol.HISTORY, Modifier.size(68.dp), MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(20.dp))
            Text("履歴はありません", style = MaterialTheme.typography.titleLarge)
        }
    } else {
        val dates = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton({ prefs.record(null) }) { Text("履歴を消去") }
                }
            }
            items(list) { row ->
                ListItem(
                    modifier = Modifier.clip(MaterialTheme.shapes.medium),
                    colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                    content = {
                        Text(row.title + if (row.count > 1) " ほか${row.count - 1}個" else "",
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    },
                    overlineContent = {
                        Text(listOfNotNull(row.action.label, row.peer, row.route?.title).joinToString(" ・ "),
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
                            Box(Modifier.semantics { contentDescription = "ファイルを共有" }) { Glyph(Symbol.SHARE) }
                        }
                    })
            }
        }
    }
}
