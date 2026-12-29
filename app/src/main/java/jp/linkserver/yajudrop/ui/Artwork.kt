package jp.linkserver.yajudrop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.unit.dp

enum class Symbol { DROP, CONVERT, HISTORY, DOWNLOAD, PLUS, WIFI, NEARBY, PHONE, FILE, SHARE, SPARK }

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
                Symbol.NEARBY -> {
                    repeat(3) { i -> rotate(120f * i, Offset(12f, 12f)) {
                        drawArc(tint, 20f, 80f, false, Offset(3f,3f), Size(18f,18f), style = line)
                    } }
                    drawCircle(tint, 3.5f, Offset(12f, 12f))
                }
                Symbol.PHONE, Symbol.FILE -> {
                    drawRoundRect(tint, Offset(5f,2f), Size(14f,20f), CornerRadius(3f), style = line)
                    if (symbol == Symbol.PHONE) segment(11, 18, 13, 18)
                    else { segment(9, 8, 13, 8); segment(9, 12, 15, 12) }
                }
                Symbol.SHARE -> {
                    listOf(Offset(5f,12f), Offset(18f,5f), Offset(18f,19f)).forEach { drawCircle(tint, 3f, it) }
                    segment(5, 12, 18, 5); segment(5, 12, 18, 19)
                }
                Symbol.SPARK -> spark(tint, Offset(12f, 12f), 10f)
            }
        }
    }
}

private fun DrawScope.spark(color: Color, center: Offset, radius: Float) {
    translate(center.x, center.y) {
        drawPath(Path().apply {
            moveTo(0f,-radius)
            quadraticTo(1f,-1f,radius,0f)
            quadraticTo(1f,1f,0f,radius)
            quadraticTo(-1f,1f,-radius,0f)
            quadraticTo(-1f,-1f,0f,-radius)
        }, color)
    }
}

/** Paper plane assembled from the same square pieces as the conversion animation. */
@Composable
fun Emblem(receive: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Canvas(modifier) {
        val factor = minOf(size.width / 230f, size.height / 140f)
        translate(center.x - 115f * factor, center.y - 70f * factor) {
            scale(factor, Offset.Zero) {
                val purple = colors.primary
                val accent = colors.tertiary
                val paper = colors.surfaceContainerLowest
                drawCircle(colors.primary.copy(alpha = .10f), 61f, Offset(116f, 70f))
                drawCircle(colors.primary.copy(alpha = .13f), 48f, Offset(116f, 70f))
                spark(accent, Offset(54f, 33f), 15f)
                spark(purple, Offset(183f, 97f), 11f)
                spark(accent, Offset(194f, 53f), 6f)
                if (receive) {
                    drawRoundRect(purple, Offset(75f, 77f), Size(82f, 39f), CornerRadius(16f))
                    drawRoundRect(paper, Offset(87f, 84f), Size(58f, 14f), CornerRadius(9f))
                    val path = Path().apply {
                        moveTo(116f, 22f); lineTo(116f, 78f)
                        moveTo(95f, 57f); lineTo(116f, 78f); lineTo(137f, 57f)
                    }
                    drawPath(path, accent, style = Stroke(13f, cap = StrokeCap.Round, join = StrokeJoin.Round))
                } else {
                    rotate(-7f, Offset(118f, 69f)) {
                        drawPath(Path().apply {
                            moveTo(63f, 59f); lineTo(167f, 26f); lineTo(130f, 116f)
                            lineTo(109f, 80f); close()
                        }, purple)
                        drawPath(Path().apply {
                            moveTo(109f, 80f); lineTo(167f, 26f); lineTo(93f, 73f)
                            lineTo(96f, 107f); close()
                        }, paper)
                        drawPath(Path().apply {
                            moveTo(109f, 80f); lineTo(96f, 107f); lineTo(118f, 95f); close()
                        }, accent)
                    }
                }
                listOf(Offset(39f, 86f), Offset(56f, 98f), Offset(56f, 81f), Offset(72f, 89f)).forEachIndexed { i, p ->
                    drawRoundRect(if (i % 2 == 0) accent else purple, p, Size(7f+i,7f+i), CornerRadius(2f))
                }
            }
        }
    }
}
