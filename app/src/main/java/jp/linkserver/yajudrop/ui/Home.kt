package jp.linkserver.yajudrop.ui

import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.draw.drawWithContent
import jp.linkserver.yajudrop.BuildConfig
import jp.linkserver.yajudrop.transfer.quickshare.linkTrace
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import jp.linkserver.pyrite.screen.PyriteScreenScaffold
import jp.linkserver.yajudrop.*
import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.data.*
import jp.linkserver.yajudrop.session.*
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.lan.*
import kotlinx.coroutines.*
import kotlin.math.roundToInt

@Composable
fun Home(app: YajuDrop, options: Options, tab: Tab, selection: Selection, lan: Discovery, quick: Discovery, nearby: Discovery,
    extract: Boolean, access: AccessPrompt?, tap: Boolean, reduced: Boolean,
    updateAction: @Composable () -> Unit, openSettings: () -> Unit, onTab: (Tab) -> Unit, onExtract: (Boolean) -> Unit,
    pick: () -> Unit, convertFiles: () -> Unit, search: () -> Unit, changeRoute: (Route) -> Unit) {
    val convert = tab == Tab.CONVERT
    val restore = convert && extract
    val empty = selection.sources.isEmpty()
    val mta by app.hub.mtaState.collectAsStateWithLifecycle()
    val receivers = listOf(lan, nearby, quick, mta)
    val filter = options.route.takeUnless { options.automatic }
    val states = receivers.filter { filter == null || it.route == filter }
    val warning = states.firstOrNull { it.ready && it.warning != null }?.warning
        ?: states.takeIf { it.none { route -> route.ready || route.starting } }
            ?.mapNotNull { it.warning }?.joinToString("\n")?.ifEmpty { null }
    HomeScaffold(tab, onTab, openSettings, updateAction) { rail ->
        if (tab == Tab.HISTORY) {
            History(app.prefs, options)
            return@HomeScaffold
        }
        val idle = !convert && empty
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            if (convert || !empty && filter != null) {
                Box(Modifier.widthIn(max = if (rail) 744.dp else 620.dp).fillMaxWidth()
                    .padding(horizontal = if (rail) 28.dp else 20.dp).padding(top = 16.dp)) {
                    if (convert) {
                        PairButtons(listOf(stringResource(R.string.encode), stringResource(R.string.restore)),
                            if (extract) 1 else 0, reduced) { onExtract(it == 1) }
                    } else {
                        val routes = Route.entries
                        PairButtons(routes.map { stringResource(it.titleRes) }, routes.indexOf(options.route),
                            reduced, network = true) { changeRoute(routes[it]) }
                    }
                }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                val split = rail && maxWidth >= 752.dp && !(restore && empty)
                val markSize = when {
                    split -> minOf(maxWidth * .29f, maxHeight * .48f, 320.dp)
                    rail -> minOf(maxWidth * .48f, maxHeight * .32f, 288.dp)
                    else -> minOf((maxHeight - 392.dp).coerceIn(96.dp, 208.dp), (maxWidth - 40.dp) * .64f)
                }
                val device: @Composable () -> Unit = {
                    ReceiverMark(receivers.any { it.ready } && !reduced, options.dynamic,
                        Modifier.size(markSize).testTag("receiver-mark").then(logoTaps(app, reduced)),
                        app.logo.collectAsStateWithLifecycle().value, app)
                    DeviceName(options.alias, receivers, search) { name -> app.prefs.update(options.copy(alias = name)) }
                }
                val notices: @Composable () -> Unit = {
                    if (!convert && access != null) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Hint(access.message)
                            TextButton(access.open) { Text(access.label) }
                        }
                    } else if (!convert && (empty || filter == Route.QUICK_SHARE) &&
                        !quick.ready && quick.warning != null &&
                        androidx.activity.compose.LocalActivity.current?.isInMultiWindowMode == true) {
                        Hint(stringResource(R.string.close_quick_share))
                    } else if (!convert && !empty && warning != null) {
                        Hint(warning)
                    }
                }
                val files: @Composable () -> Unit = {
                    when {
                        selection.loading -> LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                        empty -> Button(pick, shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp)) {
                            Glyph(if (restore) Symbol.FILE else Symbol.PLUS)
                            Spacer(Modifier.width(10.dp))
                            Text(if (restore) stringResource(R.string.choose_png) else stringResource(R.string.choose_file),
                                style = MaterialTheme.typography.titleMedium)
                        }
                        else -> Selected(selection, restore, pick, app::removeSelected, app::clearSelection, rail)
                    }
                    selection.message?.let { Hint(it) }
                }
                val actions: @Composable () -> Unit = {
                    if (!convert && !empty && (access == null || states.any { it.ready })) {
                        Destinations(app, filter, states, destinations(lan, quick, filter, nearby, mta), tap, search)
                    }
                    if (!restore && !selection.loading) {
                        PresetStrip(options.preset, rail, split) { app.prefs.update(options.copy(preset = it)) }
                    }
                    if (convert && !empty) {
                        Button(onClick = convertFiles, shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
                            enabled = !extract || selection.sources.size == 1) {
                            Glyph(Symbol.CONVERT)
                            Spacer(Modifier.width(10.dp))
                            Text(if (extract) stringResource(R.string.restore_save) else stringResource(R.string.encode_save),
                                style = MaterialTheme.typography.titleMedium)
                        }
                        if (extract && selection.sources.size != 1) Hint(stringResource(R.string.choose_single_png))
                    }
                }
                // Keep the file visible while the list of receivers grows or scrolls.
                val scroll = key(selection.sources, restore) { rememberScrollState() }
                if (split) {
                    Row(Modifier.widthIn(max = 1200.dp).fillMaxSize().padding(horizontal = 32.dp, vertical = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(36.dp)) {
                        val left = Modifier.weight(1f).fillMaxHeight().testTag("source-pane")
                        val panel = idle || convert && empty
                        WorkspaceColumn(if (panel) left.background(MaterialTheme.colorScheme.surfaceContainer,
                            MaterialTheme.shapes.extraLarge).padding(horizontal = 24.dp) else left,
                            rememberScrollState(), centered = true, spacing = 24.dp) {
                            if (idle) device() else files()
                        }
                        WorkspaceColumn(Modifier.weight(1.1f).fillMaxHeight().testTag("actions-pane"), scroll,
                            centered = empty || convert, spacing = 24.dp) {
                            notices()
                            if (idle) files()
                            actions()
                        }
                    }
                } else {
                    Column(Modifier.widthIn(max = if (rail) 744.dp else 620.dp).fillMaxSize()
                        .padding(horizontal = if (rail) 28.dp else 20.dp)) {
                        WorkspaceColumn(Modifier.weight(1f).fillMaxWidth(), scroll, centered = empty,
                            spacing = if (empty) 28.dp else 16.dp) {
                            if (idle) device()
                            notices()
                            files()
                            actions()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkspaceColumn(modifier: Modifier, scroll: ScrollState, centered: Boolean, spacing: Dp,
    content: @Composable () -> Unit) {
    BoxWithConstraints(modifier) {
        Column(Modifier.fillMaxWidth().verticalScroll(scroll).heightIn(min = maxHeight).padding(vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(spacing,
                if (centered) Alignment.CenterVertically else Alignment.Top)) {
            content()
        }
    }
}

@Composable
private fun HomeScaffold(tab: Tab, onTab: (Tab) -> Unit, openSettings: () -> Unit,
    updateAction: @Composable () -> Unit, content: @Composable (Boolean) -> Unit) {
    val state = rememberSaveableStateHolder()
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val rail = maxWidth >= 600.dp && maxHeight >= 480.dp
        Row(Modifier.fillMaxSize()) {
            if (rail) {
                NavigationRail(containerColor = colors.surfaceContainer, modifier = Modifier.testTag("navigation-rail")) {
                    Spacer(Modifier.height(64.dp))
                    Tab.entries.forEach { item ->
                        NavigationRailItem(selected = tab == item, onClick = { onTab(item) },
                            icon = { Glyph(item.symbol) }, label = { Text(stringResource(item.labelRes)) })
                    }
                }
            }
            PyriteScreenScaffold(if (tab == Tab.SEND) stringResource(R.string.app_name) else stringResource(tab.labelRes),
                modifier = Modifier.weight(1f), actions = {
                    updateAction()
                    IconButton(openSettings) { Icon(Icons.Default.Settings, stringResource(R.string.settings)) }
                }) { padding ->
                Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding(),
                    bottom = if (rail) padding.calculateBottomPadding() else 0.dp)) {
                    Box(Modifier.weight(1f).fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
                        contentAlignment = Alignment.TopCenter) {
                        state.SaveableStateProvider(tab.name) { content(rail) }
                    }
                    if (!rail) {
                        NavigationBar(containerColor = colors.surfaceContainer, tonalElevation = 0.dp) {
                            Tab.entries.forEach { item ->
                                NavigationBarItem(selected = tab == item, onClick = { onTab(item) },
                                    icon = { Glyph(item.symbol) }, label = { Text(stringResource(item.labelRes)) })
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun PairButtons(labels: List<String>, selected: Int, reduced: Boolean, network: Boolean = false,
    onSelect: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val scale = LocalDensity.current.fontScale
        val icons = network && maxWidth.value >= (if (labels.size >= 4) 560 else 420) * scale
        val stacked = network && maxWidth.value < 300 * scale
        val twoColumns = network && labels.size == 4 && !stacked && maxWidth.value < 416 * scale
        FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp), maxItemsInEachRow = if (stacked) 1 else if (twoColumns) 2 else labels.size) {
            labels.forEachIndexed { i, label ->
                val checked = i == selected
                val growth by animateFloatAsState(if (checked) 1f else 0f,
                    animationSpec = if (reduced) snap() else MaterialTheme.motionScheme.defaultSpatialSpec(),
                    label = "mode")
                val fraction = growth.coerceIn(0f, 1f)
                val inside = (12 + 38 * fraction).roundToInt()
                val shape = when {
                    stacked || twoColumns -> RoundedCornerShape(inside)
                    i == 0 -> RoundedCornerShape(50, inside, inside, 50)
                    i == labels.lastIndex -> RoundedCornerShape(inside, 50, 50, inside)
                    else -> RoundedCornerShape(inside)
                }
                Surface(selected = checked, onClick = { if (!checked) onSelect(i) },
                    modifier = Modifier.weight(1f + .22f * growth).semantics { role = Role.RadioButton },
                    shape = shape, color = lerp(colors.surfaceContainerHigh, colors.secondaryContainer, fraction),
                    contentColor = lerp(colors.onSurfaceVariant, colors.onSecondaryContainer, fraction)) {
                    Row(Modifier.heightIn(min = 50.dp)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                        if (icons) {
                            Glyph(when (Route.entries[i]) {
                                Route.LAN -> Symbol.WIFI
                                Route.NEARBY -> Symbol.YAJUDROP
                                Route.MTA -> Symbol.SHARE
                                Route.QUICK_SHARE -> Symbol.QUICK_SHARE
                            }, Modifier.size(21.dp))
                            Spacer(Modifier.width(7.dp))
                        }
                        Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceName(alias: String, states: List<Discovery>, retry: () -> Unit, rename: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val ready = states.filter { it.ready }
    val status = when {
        ready.size == states.size -> stringResource(R.string.listening)
        ready.size == 1 -> stringResource(R.string.listening_route, stringResource(ready.first().route.titleRes))
        ready.isNotEmpty() -> pluralStringResource(R.plurals.listening_routes, ready.size, ready.size)
        states.any { it.starting } -> stringResource(R.string.preparing)
        states.any { it.warning != null } -> stringResource(R.string.unavailable)
        else -> null
    }
    var details by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf(false) }
    if (editing) DeviceNameDialog(alias, { editing = false }, rename)
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(alias, Modifier.clip(MaterialTheme.shapes.medium)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.edit_device_name)) { editing = true }
            .heightIn(min = 48.dp).wrapContentHeight().padding(horizontal = 8.dp),
            style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis)
        if (status != null) {
            Row(Modifier.heightIn(min = 48.dp).clip(CircleShape).clickable(onClickLabel = stringResource(R.string.device_info)) { details = true }
                .padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(8.dp).background(if (ready.isNotEmpty()) colors.primary else colors.outline, CircleShape))
                Text(status, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                Icon(Icons.Default.Info, stringResource(R.string.device_info), Modifier.size(18.dp), tint = colors.onSurfaceVariant)
            }
        }
    }
    if (details) {
        AlertDialog(onDismissRequest = { details = false }, title = { Text(alias) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    states.forEach { state ->
                        Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(stringResource(state.route.titleRes), style = MaterialTheme.typography.titleMedium)
                            if (state.ready) {
                                Spacer(Modifier.weight(1f))
                                Icon(Icons.Default.Check, stringResource(R.string.listening), tint = colors.primary)
                            } else {
                                val label = when {
                                    state.starting -> stringResource(R.string.preparing)
                                    state.warning == null -> stringResource(R.string.permission_needed)
                                    !state.retryable -> state.warning
                                    else -> stringResource(R.string.disconnected)
                                }
                                Text(label, style = MaterialTheme.typography.bodyMedium,
                                    color = colors.onSurfaceVariant)
                            }
                        }
                        state.local?.let { peer ->
                            Text(stringResource(R.string.device_endpoint, peer.address, peer.port.toString(), peer.fingerprint.take(12).chunked(4).joinToString(" ")))
                        }
                        if (state.retryable) state.warning?.let { Hint(it) }
                    }
                }
            },
            dismissButton = {
                if (states.any { !it.ready && it.retryable && it.warning != null }) {
                    TextButton(retry) { Text(stringResource(R.string.reconnect)) }
                }
            },
            confirmButton = { TextButton({ details = false }) { Text(stringResource(R.string.close)) } })
    }
}

@Composable
fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 6.dp))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Selected(selection: Selection, restore: Boolean, pick: () -> Unit, remove: (Int) -> Unit, clear: () -> Unit, large: Boolean) {
    val sources = selection.sources
    var review by rememberSaveable { mutableStateOf(false) }
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when (val preview = selection.preview) {
                is FilePreview.Collage -> SelectionCollage(sources, preview, large)
                is FilePreview.Clipboard -> ClipboardPreview(preview.text,
                    Modifier.fillMaxWidth().heightIn(max = 154.dp).padding(vertical = 16.dp))
                FilePreview.Generic -> FileTypePreview(sources.first().name,
                    Modifier.fillMaxWidth().padding(vertical = 16.dp))
                is FilePreview.Image -> {
                    val image = preview.bitmap
                    if (restore) {
                        Image(image.asImageBitmap(), stringResource(R.string.preview), Modifier.align(Alignment.CenterHorizontally)
                            .heightIn(max = if (large) 320.dp else 240.dp).aspectRatio(image.width.toFloat() / image.height)
                            .clip(MaterialTheme.shapes.medium), contentScale = ContentScale.Fit)
                    } else Photo(image, stringResource(R.string.preview),
                        Modifier.fillMaxWidth().height(if (large) 248.dp else 154.dp).clip(MaterialTheme.shapes.medium))
                }
                null -> Unit
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(start = 6.dp)) {
                    Text(if (sources.first().pastedText != null) stringResource(R.string.clipboard) else sources.first().name, style = MaterialTheme.typography.titleMedium, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                    val count = pluralStringResource(R.plurals.item_count, sources.size, sources.size)
                    Text(if (sources.all { it.size != null })
                        stringResource(R.string.with_size, count, amount(sources.sumOf { it.size!! })) else count, style = MaterialTheme.typography.bodySmall)
                }
                TextButton(pick) { Text(stringResource(R.string.change)) }
                IconButton(clear) { Icon(Icons.Default.Close, stringResource(R.string.clear_selection)) }
            }
            if (sources.size > 1) {
                FilledTonalButton({ review = true }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.review_selection)) }
            }
        }
    }
    if (review && sources.size > 1) {
        ModalBottomSheet(onDismissRequest = { review = false }) {
            Text(stringResource(R.string.selected_files), style = MaterialTheme.typography.titleLarge,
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
                            }) { Icon(Icons.Default.Close, stringResource(R.string.remove_file, source.name)) }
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
    Box(modifier.aspectRatio(preset.aspectRatio).background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
        image?.let { Image(it.asImageBitmap(), null, Modifier.matchParentSize(), contentScale = ContentScale.Fit) }
    }
}

@Composable
private fun PresetStrip(selected: Preset, rail: Boolean, split: Boolean, change: (Preset) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.actor), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(12.dp))
            Text(stringResource(selected.titleRes), color = colors.primary, style = MaterialTheme.typography.labelLarge)
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val presets = Preset.entries
            val gap = 8.dp
            fun rowHeight(row: List<Preset>): Dp {
                val ratios = row.sumOf { it.aspectRatio.toDouble() }.toFloat()
                return (maxWidth - gap * (row.size - 1) - 2.dp) / ratios
            }
            if (rail && (split || rowHeight(presets) < 54.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                    presets.chunked(4).forEach { row ->
                        val height = rowHeight(row).coerceAtMost(148.dp)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap, Alignment.CenterHorizontally)) {
                            row.forEach { preset -> PresetButton(preset, selected, height, change) }
                        }
                    }
                }
            } else {
                val start = (selected.ordinal - 1).coerceAtLeast(0)
                val list = rememberLazyListState(initialFirstVisibleItemIndex = start)
                // The other tab can change the selection while this row keeps its scroll position.
                LaunchedEffect(selected) {
                    if (list.layoutInfo.visibleItemsInfo.none { it.index == selected.ordinal }) {
                        list.scrollToItem(start)
                    }
                }
                val height = if (rail) rowHeight(presets) else 70.dp
                LazyRow(state = list, horizontalArrangement = Arrangement.spacedBy(gap)) {
                    items(presets, key = { it.id }) { preset -> PresetButton(preset, selected, height, change) }
                }
            }
        }
    }
}

@Composable
private fun PresetButton(preset: Preset, selected: Preset, height: Dp, change: (Preset) -> Unit) {
    val title = stringResource(preset.titleRes)
    val isSelected = preset == selected
    Surface(selected = isSelected, onClick = { change(preset) }, shape = RoundedCornerShape(19.dp),
        border = if (isSelected) BorderStroke(3.dp, MaterialTheme.colorScheme.primary) else null,
        modifier = Modifier.semantics { contentDescription = title }) {
        PresetPreview(preset, Modifier.height(height))
    }
}

@Composable
private fun Destinations(app: YajuDrop, filter: Route?, states: List<Discovery>, peers: List<Peer>,
    tap: Boolean, search: () -> Unit) {
    if (states.none { it.ready || it.retryable }) return
    val local = states.firstOrNull { it.route == Route.LAN }?.local
    var manual by rememberSaveable(filter, local) { mutableStateOf(false) }
    var target by remember(filter, local) { mutableStateOf<Peer?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.destination), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            IconButton(search) { Icon(Icons.Default.Refresh, stringResource(R.string.search_again)) }
        }
        if (peers.isEmpty() && states.any { it.starting }) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
        else if (peers.isEmpty() && states.any { it.ready && it.warning == null }) {
            Hint(when (states.filter { it.ready }.singleOrNull()?.route) {
                null -> stringResource(R.string.search_hint)
                Route.LAN -> stringResource(R.string.search_lan_hint)
                Route.NEARBY -> stringResource(R.string.search_nearby_hint)
                Route.MTA -> stringResource(R.string.search_mta_hint)
                Route.QUICK_SHARE -> stringResource(R.string.search_quick_hint)
            })
        }
        if (tap) Hint(stringResource(R.string.tap_hint))
        peers.forEach { peer ->
            key(peer.key, peer.quickTarget) {
                val timing = if (BuildConfig.DEBUG && peer.direct) remember(peer.direct) {
                    var first = true
                    Modifier.drawWithContent {
                        drawContent()
                        if (first) {
                            first = false
                            linkTrace { "private peer drawn" }
                        }
                    }
                } else Modifier
                DestinationCard(peer, timing) {
                    if (peer.direct) linkTrace { "private peer tapped" }
                    app.begin(Action.SEND, peer)
                }
            }
        }
        if (local != null) TextButton({ manual = true }) { Text(stringResource(R.string.connect_ip)) }
    }
    if (manual) {
        var value by rememberSaveable { mutableStateOf("") }
        val ip = value.substringBefore(':').trim()
        val port = value.substringAfter(':', PORT.toString()).toIntOrNull()
        AlertDialog(onDismissRequest = { manual = false }, title = { Text(stringResource(R.string.add_destination)) },
            text = { OutlinedTextField(value, { value = it }, singleLine = true, label = { Text(stringResource(R.string.address_port)) },
                placeholder = { Text(stringResource(R.string.endpoint_example)) }) },
            confirmButton = { TextButton({
                manual = false
                app.hub.connect(ip, port!!) { target = it }
            }, enabled = port in 1..65535 && ip.matches(Regex("[0-9.]{7,15}"))) { Text(stringResource(R.string.connect)) } },
            dismissButton = { TextButton({ manual = false }) { Text(stringResource(R.string.cancel)) } })
    }
    target?.let { peer ->
        SendConfirm(peer, { target = null; app.begin(Action.SEND, peer) }, { target = null })
    }
}

@Composable
fun SendConfirm(peer: Peer, send: () -> Unit, dismiss: () -> Unit) {
    val name = peer.alias.ifEmpty { stringResource(R.string.device_unnamed) }
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.send_to, name)) },
        text = { Text(stringResource(R.string.device_identity, peer.address, peer.fingerprint.take(12).chunked(4).joinToString(" "))) },
        confirmButton = { Button(send) { Text(stringResource(R.string.send)) } },
        dismissButton = { TextButton(dismiss) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun DestinationCard(peer: Peer, modifier: Modifier = Modifier, send: () -> Unit) {
    val name = peer.alias.ifEmpty { stringResource(R.string.device_unnamed) }
    var details by remember(peer.key) { mutableStateOf(false) }
    ListItem(
        content = { Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        leadingContent = { DeviceGlyph(peer.yaju) },
        supportingContent = { Text(stringResource(peer.labelRes)) },
        trailingContent = {
            IconButton({ details = true }) { Icon(Icons.Default.Info, stringResource(R.string.device_details)) }
        },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = modifier.clip(MaterialTheme.shapes.medium).clickable(onClick = send)
    )
    if (details) AlertDialog(
        onDismissRequest = { details = false },
        title = { Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(peer.labelRes))
                if (peer.route == Route.LAN) {
                    Text(stringResource(R.string.ip_address, peer.address))
                    Text(stringResource(R.string.port_number, peer.port.toString()))
                    if (peer.fingerprint.isNotBlank()) Text(stringResource(R.string.device_id, peer.fingerprint.take(12).chunked(4).joinToString(" ")))
                } else {
                    val id = peer.discoveryId.ifBlank { peer.address }
                    if (id.isNotBlank()) Text(stringResource(R.string.temporary_id, id))
                }
            }
        },
        confirmButton = { TextButton({ details = false }) { Text(stringResource(R.string.close)) } }
    )
}

@Composable
internal fun DeviceGlyph(yaju: Boolean) {
    if (yaju) Glyph(Symbol.YAJUDROP, tint = MaterialTheme.colorScheme.primary)
    else Glyph(Symbol.PHONE)
}
