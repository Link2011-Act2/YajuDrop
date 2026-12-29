package jp.linkserver.yajudrop.ui

import android.graphics.Bitmap
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import jp.linkserver.pyrite.screen.PyriteScreenScaffold
import jp.linkserver.yajudrop.*
import jp.linkserver.yajudrop.data.*
import jp.linkserver.yajudrop.session.*
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.lan.*
import kotlinx.coroutines.*

@Composable
fun Home(app: YajuDrop, options: Options, tab: Tab, selection: Selection, discovery: Discovery,
    extract: Boolean, missing: Boolean, blocked: Boolean, tap: Boolean,
    openSettings: () -> Unit, onTab: (Tab) -> Unit, onExtract: (Boolean) -> Unit,
    pick: () -> Unit, convertFiles: () -> Unit, search: (Boolean) -> Unit, changeRoute: (Route) -> Unit,
    openPermissions: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val state = rememberSaveableStateHolder()
    PyriteScreenScaffold(if (tab == Tab.SEND) "YajuDrop" else tab.label, actions = {
        IconButton(openSettings) { Icon(Icons.Default.Settings, "設定") }
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.weight(1f).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .widthIn(max = 620.dp).fillMaxWidth()) {
                state.SaveableStateProvider(tab.name) {
                    if (tab == Tab.HISTORY) History(app.prefs)
                    else {
                        val convert = tab == Tab.CONVERT
                        val sending = !convert && selection.sources.isNotEmpty()
                        val waiting = !convert && discovery.receiving && discovery.route != null
                        val receive = waiting || (convert && extract)
                        val scroll = rememberScrollState()
                        LaunchedEffect(selection.sources, waiting) { scroll.scrollTo(0) }
                        Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 18.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Spacer(Modifier.height(0.dp))
                            if (convert) {
                                PairButtons(listOf("PNGに変換", "元に戻す"), if (extract) 1 else 0) { onExtract(it == 1) }
                            } else {
                                PairButtons(Route.entries.map { it.title }, options.route.ordinal, true) {
                                    changeRoute(Route.entries[it])
                                }
                            }
                            when {
                                waiting -> {
                                    Hero(true, when {
                                        discovery.starting -> "受信の準備中"
                                        discovery.waitingForWifi -> "Wi-Fiの接続待ち"
                                        else -> "受信待機中"
                                    },
                                        options.alias, "待機を終了", app.hub::stop, Symbol.DOWNLOAD)
                                    discovery.local?.let { LocalInfo(it) }
                                    if (options.route == Route.NEARBY) Hint("相手の端末で「${options.alias}」を選んでください")
                                }
                                selection.loading -> LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                                selection.sources.isEmpty() -> {
                                    Hero(receive, when {
                                        receive -> "ファイルを復元"
                                        convert -> "PNGを作る"
                                        else -> "ファイルを送る"
                                    }, when {
                                        receive -> "YajuDropで作成したPNGを選んでください"
                                        convert -> "複数のファイルも1枚にまとめられます"
                                        else -> "写真も動画も、まとめて1枚に"
                                    }, if (receive) "PNGを選ぶ" else "ファイルを選ぶ", pick,
                                        if (receive) Symbol.FILE else Symbol.PLUS)
                                    if (!convert) {
                                        FilledTonalButton({ search(true) }, modifier = Modifier.fillMaxWidth().heightIn(min = 62.dp),
                                            shapes = ButtonDefaults.shapes()) {
                                            Glyph(Symbol.DOWNLOAD)
                                            Spacer(Modifier.width(10.dp))
                                            Text("受信を待つ", style = MaterialTheme.typography.titleMedium)
                                        }
                                    }
                                }
                                else -> Selected(selection, pick, { index ->
                                    app.select(selection.sources.filterIndexed { i, _ -> i != index }.map { it.uri })
                                }) {
                                    app.clearSelection()
                                    app.hub.stop()
                                }
                            }
                            if (missing && !convert) {
                                Surface(shape = MaterialTheme.shapes.medium, color = colors.errorContainer) {
                                    Column(Modifier.padding(16.dp)) {
                                        Text("端末を探すにはアクセスの許可が必要です")
                                        if (blocked) TextButton(openPermissions) { Text("設定を開く") }
                                        else TextButton({ search(!sending) }) { Text("アクセスを許可") }
                                    }
                                }
                            }
                            selection.message?.let { Hint(it) }
                            if (!convert) discovery.warning?.let { Hint(it) }
                            if (!receive && !selection.loading) {
                                PresetStrip(options.preset) { app.prefs.update(options.copy(preset = it)) }
                            }
                            if (convert && selection.sources.isNotEmpty()) {
                                Button(onClick = convertFiles,
                                    shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
                                    enabled = !extract || selection.sources.size == 1) {
                                    Glyph(Symbol.CONVERT)
                                    Spacer(Modifier.width(10.dp))
                                    Text(if (extract) "復元して保存" else "PNGに変換して保存", style = MaterialTheme.typography.titleMedium)
                                }
                                if (extract && selection.sources.size != 1) Hint("復元するPNGを1枚選んでください")
                            }
                            if (sending && !waiting && !missing) {
                                Destinations(app, discovery, tap, { search(false) })
                            }
                            Spacer(Modifier.height(8.dp))
                        }
                    }
                }
            }
            NavigationBar(containerColor = colors.surfaceContainer, tonalElevation = 0.dp) {
                Tab.entries.forEach { item ->
                    NavigationBarItem(selected = tab == item, onClick = { onTab(item) },
                        icon = { Glyph(item.symbol) }, label = { Text(item.label) })
                }
            }
        }
    }
}

@Composable
private fun PairButtons(labels: List<String>, selected: Int, network: Boolean = false, onSelect: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        labels.forEachIndexed { i, label ->
            val colors = MaterialTheme.colorScheme
            val checked = i == selected
            val inside = if (checked) 30.dp else 7.dp
            val shape = if (i == 0) RoundedCornerShape(30.dp, inside, inside, 30.dp)
                else RoundedCornerShape(inside, 30.dp, 30.dp, inside)
            Surface(selected = checked, onClick = { if (!checked) onSelect(i) },
                modifier = Modifier.weight(1f), shape = shape,
                color = if (checked) colors.secondaryContainer else colors.surfaceContainerHigh,
                contentColor = if (checked) colors.onSecondaryContainer else colors.onSurfaceVariant) {
                Row(Modifier.heightIn(min = 50.dp).padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    if (network) {
                        Glyph(if (i == 0) Symbol.WIFI else Symbol.NEARBY, Modifier.size(21.dp))
                        Spacer(Modifier.width(7.dp))
                    }
                    Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun Hero(receive: Boolean, title: String, subtitle: String, button: String,
    click: () -> Unit, icon: Symbol) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.primaryContainer,
        modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Emblem(receive, Modifier.fillMaxWidth().height(126.dp))
            Spacer(Modifier.height(8.dp))
            Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            Text(subtitle, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(20.dp))
            Button(onClick = click, shapes = ButtonDefaults.shapes(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 58.dp)) {
                Glyph(icon)
                Spacer(Modifier.width(8.dp))
                Text(button, style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

@Composable
fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 6.dp))
}

@Composable
private fun LocalInfo(peer: Peer) {
    ListItem(content = { Text("${peer.address}:${peer.port}") },
        supportingContent = { Text("端末ID  ${peer.fingerprint.take(12).chunked(4).joinToString(" ")}") },
        leadingContent = { Glyph(Symbol.WIFI) }, modifier = Modifier.clip(MaterialTheme.shapes.medium))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Selected(selection: Selection, pick: () -> Unit, remove: (Int) -> Unit, clear: () -> Unit) {
    val sources = selection.sources
    var review by rememberSaveable { mutableStateOf(false) }
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val image = selection.preview
            if (image != null) Photo(image, "プレビュー",
                Modifier.fillMaxWidth().height(154.dp).clip(MaterialTheme.shapes.medium))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(start = 6.dp)) {
                    Text(sources.first().name, style = MaterialTheme.typography.titleMedium, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                    Text("${sources.size}個" + if (sources.all { it.size != null })
                        " ・ ${amount(sources.sumOf { it.size!! })}" else "", style = MaterialTheme.typography.bodySmall)
                }
                TextButton(pick) { Text("変更") }
                IconButton(clear) { Icon(Icons.Default.Close, "選択を解除") }
            }
            if (sources.size > 1) {
                FilledTonalButton({ review = true }, Modifier.fillMaxWidth()) { Text("選択したファイルを確認") }
            }
        }
    }
    if (review && sources.size > 1) {
        ModalBottomSheet(onDismissRequest = { review = false }) {
            Text("選択したファイル", style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp))
            LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding()) {
                itemsIndexed(sources) { index, source ->
                    ListItem(
                        content = { Text(source.name, maxLines = 3, overflow = TextOverflow.Ellipsis) },
                        supportingContent = { source.size?.let { Text(amount(it)) } },
                        leadingContent = { Glyph(Symbol.FILE) },
                        trailingContent = {
                            IconButton({
                                review = false
                                remove(index)
                            }) { Icon(Icons.Default.Close, "${source.name} を選択から外す") }
                        })
                }
            }
        }
    }
}

@Composable
fun PresetPreview(preset: Preset, modifier: Modifier) {
    val context = LocalContext.current
    val image by produceState<Bitmap?>(null, preset) {
        value = withContext(Dispatchers.IO) { preset.image(context) }
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
        image?.let { Photo(it, null, Modifier.matchParentSize()) }
    }
}

@Composable
private fun PresetStrip(selected: Preset, change: (Preset) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val list = rememberLazyListState(initialFirstVisibleItemIndex = (selected.ordinal - 1).coerceAtLeast(0))
    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("表紙", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(12.dp))
            Text(selected.title, color = colors.primary, style = MaterialTheme.typography.labelLarge)
        }
        LazyRow(state = list, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(Preset.entries, key = { it.id }) { preset ->
                val isSelected = preset == selected
                val shape = RoundedCornerShape(19.dp)
                Surface(selected = isSelected, onClick = { change(preset) }, shape = shape,
                    border = if (isSelected) BorderStroke(3.dp, colors.primary) else null,
                    modifier = Modifier.size(76.dp, 70.dp).semantics { contentDescription = preset.title }) {
                    PresetPreview(preset, Modifier.padding(if (isSelected) 5.dp else 0.dp)
                        .fillMaxSize().clip(RoundedCornerShape(if (isSelected) 14.dp else 19.dp)))
                }
            }
        }
    }
}

@Composable
private fun Destinations(app: YajuDrop, state: Discovery, tap: Boolean, search: () -> Unit) {
    var manual by rememberSaveable { mutableStateOf(false) }
    var target by remember { mutableStateOf<Peer?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("送信先", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            IconButton(search) { Icon(Icons.Default.Refresh, "端末を再検索") }
        }
        if (state.route == null) FilledTonalButton(search) { Text("端末を探す") }
        else if (state.peers.isEmpty() && !state.waitingForWifi) {
            if (state.starting) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
            Hint(if (state.route == Route.LAN) "同じWi-Fiで相手の受信画面を開いてください"
                else "相手の端末でNearbyを選び、受信を待ってください")
        }
        if (tap) Hint("端末をかざしても送信できます")
        state.peers.forEach { peer ->
            ListItem(content = { Text(peer.alias) }, leadingContent = { Glyph(Symbol.PHONE) },
                supportingContent = { Text(if (peer.route == Route.LAN) "${peer.address} ・ ${peer.fingerprint.take(12)}" else "Nearby") },
                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                modifier = Modifier.clip(MaterialTheme.shapes.medium).clickable {
                    if (peer.route == Route.NEARBY) app.begin(Action.SEND, peer) else target = peer
                })
        }
        if (state.local != null) TextButton({ manual = true }) { Text("IPアドレスで接続") }
    }
    if (manual) {
        var value by rememberSaveable { mutableStateOf("") }
        val ip = value.substringBefore(':').trim()
        val port = value.substringAfter(':', PORT.toString()).toIntOrNull()
        AlertDialog(onDismissRequest = { manual = false }, title = { Text("送信先を追加") },
            text = { OutlinedTextField(value, { value = it }, singleLine = true, label = { Text("IPアドレスとポート") },
                placeholder = { Text("192.168.1.2:53317") }) },
            confirmButton = { TextButton({
                manual = false
                app.hub.connect(ip, port!!) { target = it }
            }, enabled = port in 1..65535 && ip.matches(Regex("[0-9.]{7,15}"))) { Text("接続") } },
            dismissButton = { TextButton({ manual = false }) { Text("キャンセル") } })
    }
    target?.let { peer ->
        SendConfirm(peer, { target = null; app.begin(Action.SEND, peer) }, { target = null })
    }
}

@Composable
fun SendConfirm(peer: Peer, send: () -> Unit, dismiss: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text("${peer.alias} に送信") },
        text = { Text("${peer.address}\n端末ID  ${peer.fingerprint.take(12).chunked(4).joinToString(" ")}") },
        confirmButton = { Button(send) { Text("送信") } },
        dismissButton = { TextButton(dismiss) { Text("キャンセル") } })
}
