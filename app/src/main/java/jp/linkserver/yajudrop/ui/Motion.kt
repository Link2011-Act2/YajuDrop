package jp.linkserver.yajudrop.ui

import androidx.compose.ui.res.stringResource
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.core.graphics.scale
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import jp.linkserver.yajudrop.data.FilePreview
import jp.linkserver.yajudrop.session.*
import kotlin.math.*

/** Only the source file preview may need a backdrop. The cover defines the frame itself. */
internal class Plate(bitmap: Bitmap, cover: Boolean = false) {
    val image = bitmap.asImageBitmap()
    private val ratio = 12f / max(bitmap.width, bitmap.height)
    val blur = if (cover) null else bitmap.scale(max(1, (bitmap.width * ratio).roundToInt()),
        max(1, (bitmap.height * ratio).roundToInt())).asImageBitmap()
}

private fun DrawScope.plate(p: Plate) {
    val w = size.width
    val h = size.height
    if (p.blur == null) {
        drawImage(p.image, dstSize = IntSize(w.roundToInt(), h.roundToInt()), filterQuality = FilterQuality.Medium)
        return
    }
    val scale = min(w / p.image.width, h / p.image.height)
    val dest = IntSize((p.image.width * scale).roundToInt(), (p.image.height * scale).roundToInt())
    val fill = max(w / p.blur.width, h / p.blur.height)
    val background = IntSize((p.blur.width * fill).roundToInt(), (p.blur.height * fill).roundToInt())
    clipRect {
        drawImage(p.blur, dstOffset = IntOffset(((w - background.width) / 2).roundToInt(),
            ((h - background.height) / 2).roundToInt()), dstSize = background, filterQuality = FilterQuality.High)
    }
    drawRect(Color.Black.copy(alpha = .32f))
    drawImage(p.image, dstOffset = IntOffset(((w - dest.width) / 2).roundToInt(),
        ((h - dest.height) / 2).roundToInt()), dstSize = dest, filterQuality = FilterQuality.Medium)
}

@Composable
fun Photo(bitmap: Bitmap, description: String?, modifier: Modifier = Modifier, cover: Boolean = false) {
    val plate = remember(bitmap, cover) { Plate(bitmap, cover) }
    Canvas(modifier.semantics { if (description != null) contentDescription = description }) { plate(plate) }
}

internal fun tileTime(x: Int, y: Int, width: Int, height: Int): Float {
    val noise = ((x * 143 + y * 79 + x * y * 67) % 97) / 97f
    return .77f * (.33f * x / width + .44f * (height - y - 1) / height + .23f * noise)
}

// Keep the geometry until the viewport changes. Only the reveal fraction and
// the active highlights change per frame, including during a long conversion.
private fun Modifier.mosaic(reverse: Boolean, fraction: () -> Float) = drawWithCache {
    val columns = 13
    val rows = (columns * size.height / size.width.coerceAtLeast(1f)).roundToInt().coerceIn(5, 16)
    val dx = size.width / columns
    val dy = size.height / rows
    val starts = FloatArray(columns * rows)
    val tiles = Array(starts.size) { i ->
        val row = i / columns
        val col = i % columns
        val offset = tileTime(col, row, columns, rows)
        starts[i] = if (reverse) .77f - offset else offset
        Rect((col * dx).roundToInt().toFloat(), (row * dy).roundToInt().toFloat(),
            ((col + 1) * dx).roundToInt().toFloat(),
            ((row + 1) * dy).roundToInt().toFloat())
    }
    val mask = Path()
    val pulses = FloatArray(tiles.size)
    onDrawWithContent {
        val t = fraction()
        if (t <= 0f) return@onDrawWithContent
        if (t >= 1f) return@onDrawWithContent drawContent()
        mask.rewind()
        for (i in tiles.indices) {
            val step = (t - starts[i]) / .23f
            if (step >= .5f) mask.addRect(tiles[i])
            pulses[i] = step
        }
        clipPath(mask) { this@onDrawWithContent.drawContent() }
        for (i in tiles.indices) {
            val step = pulses[i]
            if (step <= 0f || step >= 1f) continue
            val tile = tiles[i]
            val wave = sin(step * PI.toFloat())
            val inset = tile.width * .24f * wave
            drawRoundRect(Color.White.copy(alpha = wave * .38f),
                Offset(tile.left + inset, tile.top + inset), Size(tile.width - 2 * inset, tile.height - 2 * inset),
                CornerRadius(inset, inset))
        }
    }
}

internal fun flight(action: Action, fraction: Float) =
    if (action == Action.RECEIVE) fraction - 1f else -fraction

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MotionStage(frame: Frame, reduced: Boolean, modifier: Modifier = Modifier) {
    val original = frame.original
    val cover = remember(frame.cover) { frame.cover?.let { FilePreview.Image(it) } }
    val transferring = frame.phase == Phase.TRANSFER || frame.interruptedTransfer
    val morph = frame.phase == Phase.ENCODE || frame.phase == Phase.DECODE
    val timed = remember(frame.phase, frame.started) {
        Animatable(if (reduced || !morph) 1f else
            ((SystemClock.elapsedRealtime() - frame.started).toFloat() / MORPH_MS).coerceIn(0f, 1f))
    }
    LaunchedEffect(timed) {
        if (timed.value < 1) timed.animateTo(1f, tween(((1f - timed.value) * MORPH_MS).toInt(), easing = LinearEasing))
    }
    val progress = remember(transferring, frame.started) {
        val recent = SystemClock.elapsedRealtime() - frame.started < 160
        Animatable(if (!reduced && transferring && recent) 0f else frame.fraction)
    }
    val landing = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    val fade = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val opacity by animateFloatAsState(
        if (frame.interruptedTransfer && !reduced) .5f else 1f,
        animationSpec = if (reduced) snap() else fade, label = "interrupted"
    )
    LaunchedEffect(progress, frame.fraction, frame.interruptedTransfer, reduced) {
        if (reduced) progress.snapTo(frame.fraction)
        else if (frame.interruptedTransfer) progress.stop()
        else if (transferring && frame.receiving && frame.finished) progress.animateTo(1f, landing)
        else progress.animateTo(frame.fraction, tween(185, easing = LinearOutSlowInEasing))
    }
    val stageShape = RoundedCornerShape(32.dp)
    val colors = MaterialTheme.colorScheme
    // A provider may withhold all bytes until the transfer succeeds. In that case the
    // incoming file follows the same flight path without guessing its cover.
    val flightPreview = cover ?: original?.takeIf { frame.action == Action.SEND } ?: FilePreview.Generic.takeIf {
        frame.receiving && transferring && (frame.bytes > 0 || frame.finished)
    }
    val before = when (frame.phase) {
        Phase.PREPARE -> original
        Phase.CONNECT, Phase.APPROVAL -> cover ?: original
        Phase.TRANSFER -> flightPreview
        Phase.SAVE, Phase.COMMIT, Phase.DONE -> if (frame.action == Action.ENCODE) cover else original
        Phase.FAILED, Phase.CANCELLED -> if (frame.interruptedTransfer) flightPreview else original ?: cover
        Phase.ENCODE -> original
        else -> cover
    }
    val after = if (frame.phase == Phase.DECODE) original else cover
    val status = stringResource(frame.statusRes)
    Box(modifier.aspectRatio(frame.coverRatio ?: (4f / 3f)).clip(stageShape).background(colors.surfaceContainerHigh)
        .border(2.dp, colors.outlineVariant, stageShape)
        .semantics { contentDescription = status }, contentAlignment = Alignment.Center) {
        // A known cover can still be entirely above the frame while the first
        // packet arrives. Keep the waiting indicator behind it until it is visible.
        val arriving = frame.receiving && frame.phase == Phase.TRANSFER && !reduced && frame.percent == 0
        if (before == null || arriving) {
            if (frame.phase.ended) Glyph(Symbol.FILE, Modifier.size(56.dp), colors.onSurfaceVariant)
            else if (reduced) Text(stringResource(frame.action.labelRes))
            else LoadingIndicator(Modifier.size(72.dp))
        }
        if (before != null) {
            Box(Modifier.fillMaxSize().graphicsLayer {
                alpha = opacity
                val p = progress.value.coerceIn(0f, frame.fraction)
                translationY = if (transferring && !reduced) flight(frame.action, p) * size.height else 0f
            }) {
                @Composable
                fun Layer(preview: FilePreview, modifier: Modifier) {
                    when (preview) {
                        is FilePreview.Collage -> PreviewCollage(preview, modifier, frame.count)
                        is FilePreview.Clipboard -> ClipboardPreview(preview.text, modifier.padding(16.dp))
                        FilePreview.Generic -> FileTypePreview(frame.title, modifier.padding(horizontal = 16.dp))
                        is FilePreview.Image -> Photo(preview.bitmap, null, modifier, cover = preview === cover)
                    }
                }
                Layer(before, Modifier.matchParentSize())
                if (morph && after != null && (!reduced || frame.finished)) {
                    val target = rememberUpdatedState(frame.fraction)
                    val reverse = frame.phase == Phase.DECODE
                    val reveal = if (reduced) Modifier else remember(progress, timed, reverse) {
                        Modifier.mosaic(reverse) { minOf(progress.value, target.value, timed.value) }
                    }
                    Layer(after, Modifier.matchParentSize().then(reveal).background(colors.surfaceContainerHigh))
                }
            }
        }
    }
}
