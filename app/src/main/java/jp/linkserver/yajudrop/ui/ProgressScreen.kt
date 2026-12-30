package jp.linkserver.yajudrop.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import jp.linkserver.pyrite.screen.*
import jp.linkserver.yajudrop.YajuDrop
import jp.linkserver.yajudrop.data.Saved
import jp.linkserver.yajudrop.data.downloadFolder
import jp.linkserver.yajudrop.session.*
import kotlinx.coroutines.*
import java.io.FileNotFoundException
import java.util.Locale
import kotlin.math.*

fun amount(value: Long): String {
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var n = value.toDouble()
    var unit = 0
    while (n >= 1000 && unit < units.lastIndex) { n /= 1000; unit++ }
    return (if (unit == 0) n.toLong().toString() else String.format(Locale.JAPAN, "%.1f", n)) + " " + units[unit]
}

@Composable
internal fun OpenSaved(files: List<Saved>, dismiss: () -> Unit) {
    val context = LocalContext.current
    fun open(item: Saved) {
        dismiss()
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(item.uri, item.mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) {
            Toast.makeText(context, "ファイルを開けません", Toast.LENGTH_SHORT).show()
        }
    }
    if (files.size == 1) LaunchedEffect(files) { open(files.single()) }
    else AlertDialog(onDismissRequest = dismiss, title = { Text("ファイルを開く") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                files.forEach { item ->
                    TextButton({ open(item) }, Modifier.fillMaxWidth()) { Text(item.name) }
                }
            }
        }, confirmButton = { TextButton(dismiss) { Text("閉じる") } })
}

internal fun Context.shareIntent(files: List<Saved>): Intent {
    val first = files.first()
    files.forEach { (contentResolver.openFileDescriptor(it.uri, "r") ?: throw FileNotFoundException()).close() }
    val intent = Intent(if (files.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE)
    intent.type = if (files.size == 1 && first.mime != "image/png") first.mime else "application/octet-stream"
    intent.clipData = ClipData.newUri(contentResolver, first.name, first.uri).apply {
        files.drop(1).forEach { addItem(ClipData.Item(it.uri)) }
    }
    if (files.size == 1) intent.putExtra(Intent.EXTRA_STREAM, first.uri)
    else intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files.map { it.uri }))
    return intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}

suspend fun Context.share(files: List<Saved>) {
    if (files.isEmpty()) return
    try {
        val intent = withContext(Dispatchers.IO) { shareIntent(files) }
        startActivity(Intent.createChooser(intent, "ファイルを共有"))
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        Toast.makeText(this, "ファイルを共有できません", Toast.LENGTH_SHORT).show()
    }
}

@Composable
fun ProgressScreen(app: YajuDrop, frame: Frame, reduced: Boolean) {
    val done = frame.phase.ended
    BackHandler(enabled = done) { app.dismiss() }
    PyriteScreenScaffold(frame.action.label, navigationIcon = {
        if (done) PyriteBackButton(app::dismiss, "戻る")
    }) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).padding(horizontal = 22.dp),
            contentAlignment = Alignment.Center) {
            val landscape = maxWidth >= 520.dp && maxWidth > maxHeight
            val compact = maxHeight < 720.dp
            // Budget for two filename lines, speed, ETA and a peer before the transfer
            // starts. These rows can appear later without resizing the cover mid-flight.
            val controls = if (compact) 396.dp else 432.dp
            val stageHeight = if (landscape) maxHeight else minOf(maxHeight * .5f,
                (maxHeight - controls).coerceAtLeast(132.dp))
            val stage: @Composable () -> Unit = {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    MotionStage(frame, reduced, Modifier.heightIn(max = stageHeight))
                }
            }
            val details: @Composable () -> Unit = {
                Column(Modifier.fillMaxSize().padding(vertical = 12.dp)) {
                    // Anchor the artwork to the viewport. Only the status rows scroll.
                    if (!landscape) {
                        stage()
                        Spacer(Modifier.height(if (compact) 18.dp else 28.dp))
                    }
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                        Status(app, frame, reduced, compact)
                    }
                    // Keep cancellation reachable even at large font scales and in split screen.
                    if (frame.canCancel) {
                        Spacer(Modifier.height(12.dp))
                        OutlinedButton(app::cancel, Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                            Text("キャンセル")
                        }
                    }
                }
            }
            if (landscape) {
                Row(Modifier.widthIn(max = 1000.dp).fillMaxHeight(), horizontalArrangement = Arrangement.spacedBy(26.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { stage() }
                    Box(Modifier.weight(1f)) { details() }
                }
            } else {
                Box(Modifier.widthIn(max = 470.dp)) { details() }
            }
        }
    }
}

@Composable
internal fun SenderPin(digits: String) {
    FlowRow(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text("PIN: $digits", Modifier.align(Alignment.CenterVertically),
            style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary)
        Text("相手と合っているか確認してください",
            Modifier.align(Alignment.CenterVertically).widthIn(min = 112.dp).weight(1f),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Status(app: YajuDrop, frame: Frame, reduced: Boolean, compact: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val text = MaterialTheme.typography
    Column(verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp)) {
        if (frame.pairingCode != null) SenderPin(frame.pairingCode)
        else Text(frame.status, style = text.headlineSmall, fontWeight = FontWeight.Bold,
            color = if (frame.error != null) colors.error else colors.onSurface,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (frame.title.isNotBlank() && frame.original !is jp.linkserver.yajudrop.data.FilePreview.Clipboard) {
            Text(frame.title + if (frame.count > 1) " ほか${frame.count - 1}個" else "",
                maxLines = 2, overflow = TextOverflow.Ellipsis, style = text.bodyLarge)
        }
        if (!frame.phase.ended) {
            if (frame.total > 0 || frame.finished) {
                val sample = frame.measuredAt
                var recent by remember(sample) { mutableStateOf(SystemClock.elapsedRealtime() - sample < 8_000) }
                LaunchedEffect(sample) {
                    if (recent) {
                        delay((sample + 8_000 - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                        recent = false
                    }
                }
                key(frame.action, frame.phase, frame.started, frame.total) {
                    MeasuredProgress(frame.fraction, frame.percent, reduced)
                }
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("${amount(frame.bytes)} / ${amount(frame.total)}", style = text.bodyMedium)
                    if (recent && frame.speed > 0) Text("${amount(frame.speed)}/秒", style = text.bodyMedium)
                }
                if (recent) frame.remainingSeconds?.let { secs ->
                    Text(if (secs > 60) "残り約${(secs + 59) / 60}分" else "残り約${secs}秒", style = text.bodySmall)
                }
            } else if (!reduced && frame.pairingCode == null) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
            frame.peer?.let { Text(it, color = colors.onSurfaceVariant, style = text.bodyMedium) }
        } else {
            frame.note?.let { Text(it, color = colors.onSurfaceVariant) }
            frame.error?.let {
                Text(it, color = colors.error)
                if (frame.phase == Phase.FAILED && app.retryable) Button(app::retry, Modifier.fillMaxWidth()) {
                    Text(if (frame.action == Action.SEND) "もう一度送信" else "もう一度変換")
                }
            }
            if (frame.phase == Phase.DONE) frame.messageText?.let { message ->
                Text(message.take(2048), maxLines = 6, overflow = TextOverflow.Ellipsis)
                FilledTonalButton({
                    val copied = runCatching {
                        context.getSystemService(android.content.ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText("YajuDrop", message))
                    }.isSuccess
                    if (!copied || android.os.Build.VERSION.SDK_INT < 33) {
                        Toast.makeText(context, if (copied) "コピーしました" else "コピーできませんでした",
                            Toast.LENGTH_SHORT).show()
                    }
                }, Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("コピー") }
            }
            if (frame.saved.isNotEmpty()) {
                Text(downloadFolder(frame.action == Action.ENCODE),
                    color = colors.onSurfaceVariant, style = text.bodyMedium)
                var opening by remember { mutableStateOf(false) }
                if (opening) OpenSaved(frame.saved) { opening = false }
                OutlinedButton({ opening = true }, Modifier.fillMaxWidth()) { Text("ファイルを開く") }
                FilledTonalButton({ scope.launch { context.share(frame.saved) } }, Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Text(if (frame.action == Action.ENCODE) "PNGファイルを共有" else "ファイルを共有")
                }
            }
            Button(app::dismiss, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                val reselect = frame.phase == Phase.FAILED && frame.action == Action.SEND &&
                    frame.route?.needsRediscovery == true
                Text(if (reselect) "送信先を選び直す" else "閉じる")
            }
        }
    }
}

// Preserve velocity across samples. A new phase (or a recreated screen) starts at
// its actual reading. Never extrapolate while waiting for the next byte count.
@Composable
private fun MeasuredProgress(target: Float, percent: Int, reduced: Boolean) {
    val position = if (reduced) rememberUpdatedState(target) else animateFloatAsState(
        target, spring(dampingRatio = 1f, stiffness = 1100f, visibilityThreshold = .0001f),
        label = "Measured progress"
    )
    val progress = remember(position, target) { { position.value.coerceIn(0f, target) } }
    val shown = remember(progress, percent) {
        derivedStateOf {
            val current = progress()
            if (current >= target) percent else (current * 100).toInt().coerceAtMost(percent)
        }
    }
    ProgressNumber(shown)
    LinearWavyProgressIndicator(progress = progress, modifier = Modifier.fillMaxWidth(),
        waveSpeed = if (reduced) 0.dp else 28.dp)
}

@Composable
private fun ProgressNumber(percent: State<Int>) {
    Text("${percent.value}%", fontSize = 62.sp, lineHeight = 70.sp,
        fontWeight = FontWeight.Black, color = MaterialTheme.colorScheme.primary)
}
