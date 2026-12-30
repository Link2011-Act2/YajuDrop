package jp.linkserver.yajudrop.ui

import androidx.compose.ui.res.stringResource
import jp.linkserver.yajudrop.R
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal fun fileExtension(name: String): String? {
    val dot = name.lastIndexOf('.')
    if (dot <= 0 || dot == name.lastIndex) return null
    val extension = name.substring(dot + 1)
    if (extension.any { it.isWhitespace() || it.isISOControl() }) return null
    return extension.uppercase()
}

@Composable
internal fun FileTypePreview(name: String, modifier: Modifier = Modifier) {
    val color = MaterialTheme.colorScheme.onSurface
    Row(modifier, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally)) {
        Glyph(Symbol.FILE, Modifier.size(26.dp), color)
        val label = fileExtension(name)?.let { stringResource(R.string.file_type, it) }
            ?: stringResource(R.string.file)
        Text(label, style = MaterialTheme.typography.titleMedium, color = color,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun ClipboardPreview(text: String, modifier: Modifier = Modifier) {
    val style = MaterialTheme.typography.titleMedium
    val color = MaterialTheme.colorScheme.onSurface
    val measurer = rememberTextMeasurer(cacheSize = 0)
    val reserved = with(androidx.compose.ui.platform.LocalDensity.current) { 26.dp.roundToPx() + 10.dp.roundToPx() }
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val bounds = Constraints(maxWidth = (constraints.maxWidth - reserved)
            .coerceAtLeast(0), maxHeight = constraints.maxHeight)
        val fallback = stringResource(R.string.clipboard)
        val label = remember(text, style, bounds, measurer, fallback) {
            if (text.isBlank() || measurer.measure(text, style, constraints = bounds).hasVisualOverflow)
                fallback else text
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Glyph(Symbol.PASTE, Modifier.size(26.dp), color)
            Text(label, style = style, color = color)
        }
    }
}

enum class Symbol { DROP, CONVERT, HISTORY, DOWNLOAD, PLUS, WIFI, QUICK_SHARE, YAJUDROP, PHONE, FILE, MEDIA, PASTE, SHARE }

@Composable
fun Glyph(symbol: Symbol, modifier: Modifier = Modifier, tint: Color = androidx.compose.material3.LocalContentColor.current) {
    Canvas(modifier.size(24.dp)) {
        scale(size.minDimension / 24f, pivot = Offset.Zero) {
            val line = Stroke(2f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            fun segment(x: Int, y: Int, a: Int, b: Int) {
                drawLine(tint, Offset(x.toFloat(), y.toFloat()), Offset(a.toFloat(), b.toFloat()), 2f, StrokeCap.Round)
            }
            fun arrow(y: Int, d: Int) {
                segment(4, y, 20, y)
                val x = if (d > 0) 20 else 4
                segment(x - 4 * d, y - 4, x, y)
                segment(x - 4 * d, y + 4, x, y)
            }
            when (symbol) {
                Symbol.MEDIA -> {
                    drawRoundRect(tint, Offset(3f, 3f), Size(18f, 18f), CornerRadius(3f), style = line)
                    drawCircle(tint, 1.6f, Offset(8f, 8f))
                    segment(4, 17, 9, 12); segment(9, 12, 12, 15)
                    segment(12, 15, 16, 10); segment(16, 10, 21, 16)
                }
                Symbol.PASTE -> {
                    drawRoundRect(tint, Offset(5f, 4f), Size(14f, 17f), CornerRadius(2f), style = line)
                    drawRoundRect(tint, Offset(8f, 2f), Size(8f, 5f), CornerRadius(2f))
                    segment(9, 11, 15, 11); segment(9, 15, 13, 15)
                }
                Symbol.DROP -> {
                    drawPath(Path().apply {
                        moveTo(12f, 2f); cubicTo(9f, 6f, 4f, 10f, 4f, 14f)
                        cubicTo(4f, 24f, 20f, 24f, 20f, 14f)
                        cubicTo(20f, 10f, 15f, 6f, 12f, 2f); close()
                    }, tint, style = line)
                    segment(12, 17, 12, 10); segment(9, 13, 12, 10); segment(15, 13, 12, 10)
                }
                Symbol.CONVERT -> { arrow(7, 1); arrow(17, -1) }
                Symbol.HISTORY -> {
                    drawArc(tint, 210f, 310f, false, Offset(3f,3f), Size(18f,18f), style = line)
                    segment(3, 4, 3, 9); segment(3, 9, 8, 9)
                    segment(12, 7, 12, 12); segment(12, 12, 16, 14)
                }
                Symbol.DOWNLOAD -> {
                    segment(12, 3, 12, 15); segment(7, 10, 12, 15); segment(17, 10, 12, 15)
                    segment(4, 17, 4, 20); segment(20, 17, 20, 20); segment(4, 20, 20, 20)
                }
                Symbol.PLUS -> { segment(12, 5, 12, 19); segment(5, 12, 19, 12) }
                Symbol.WIFI -> {
                    for (r in listOf(6f, 10f, 14f)) {
                        drawArc(tint, 225f, 90f, false, Offset(12f - r, 19f - r), Size(2*r, 2*r), style = line)
                    }
                    drawCircle(tint, 1.8f, Offset(12f, 19f))
                }
                Symbol.QUICK_SHARE -> {
                    repeat(3) { i -> rotate(120f * i, Offset(12f, 12f)) {
                        drawArc(tint, 20f, 80f, false, Offset(3f,3f), Size(18f,18f), style = line)
                    } }
                    drawCircle(tint, 3.5f, Offset(12f, 12f))
                }
                Symbol.YAJUDROP -> {
                    val hub = Offset(12f, 12f)
                    drawCircle(tint, 9f, hub, style = line)
                    drawCircle(tint, 4.5f, hub, style = line)
                    repeat(3) { i ->
                        rotate(i * 120f, pivot = hub) {
                            drawLine(tint, Offset(12f, 3f), Offset(12f, 7.5f), 2f)
                        }
                    }
                }
                Symbol.PHONE -> {
                    drawRoundRect(tint, Offset(5f,2f), Size(14f,20f), CornerRadius(3f), style = line)
                    segment(11, 18, 13, 18)
                }
                Symbol.FILE -> {
                    drawPath(Path().apply {
                        moveTo(14f, 2f)
                        lineTo(20f, 8f)
                        lineTo(20f, 20f)
                        cubicTo(20f, 21.1f, 19.1f, 22f, 18f, 22f)
                        lineTo(6f, 22f)
                        cubicTo(4.9f, 22f, 4f, 21.1f, 4f, 20f)
                        lineTo(4f, 4f)
                        cubicTo(4f, 2.9f, 4.9f, 2f, 6f, 2f)
                        close()
                        moveTo(14f, 2f)
                        lineTo(14f, 7f)
                        cubicTo(14f, 7.55f, 14.45f, 8f, 15f, 8f)
                        lineTo(20f, 8f)
                    }, tint, style = line)
                }
                Symbol.SHARE -> {
                    listOf(Offset(5f,12f), Offset(18f,5f), Offset(18f,19f)).forEach { drawCircle(tint, 3f, it) }
                    segment(5, 12, 18, 5); segment(5, 12, 18, 19)
                }
            }
        }
    }
}
