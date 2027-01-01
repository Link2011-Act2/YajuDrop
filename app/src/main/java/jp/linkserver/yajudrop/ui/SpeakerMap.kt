package jp.linkserver.yajudrop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.session.SpeakerLayout
import kotlin.math.roundToInt

@Composable
internal fun SpeakerMap(layout: SpeakerLayout, local: Int) {
    var selected by remember(layout, local) { mutableIntStateOf(local) }
    val points = remember(layout) { layout.positions() }
    val colors = MaterialTheme.colorScheme
    val measurer = rememberTextMeasurer()
    val label = MaterialTheme.typography.labelMedium
    HorizontalDivider()
    Text(stringResource(R.string.speaker_map), style = MaterialTheme.typography.titleMedium)
    Canvas(Modifier.fillMaxWidth().height(160.dp).background(colors.surfaceContainerHigh,
        MaterialTheme.shapes.large).padding(18.dp)) {
        val width = points.maxOf { it.x } - points.minOf { it.x }
        val height = points.maxOf { it.y } - points.minOf { it.y }
        val scale = minOf(size.width / width.coerceAtLeast(1.0), size.height / height.coerceAtLeast(1.0))
        val px = points.map {
            Offset(center.x + ((it.x - points.minOf { p -> p.x } - width / 2) * scale).toFloat(),
                center.y - ((it.y - points.minOf { p -> p.y } - height / 2) * scale).toFloat())
        }
        for (i in px.indices) for (j in i + 1 until px.size) {
            val active = i == selected || j == selected
            drawLine(if (active) colors.primary else colors.outlineVariant, px[i], px[j],
                if (active) 2.dp.toPx() else 1.dp.toPx())
        }
        // Keep close labels distinct while preserving the actual measured points.
        val labels = mutableListOf<Offset>()
        val radius = 12.dp.toPx()
        for (i in px.indices) {
            val dot = px[i]
            val center = (sequence {
                val offsets = listOf(0, 1, -1, 2, -2, 3, -3, 4, -4)
                for (dx in offsets) for (dy in offsets) yield(dot + Offset(dx * radius * 2.2f, dy * radius * 2.2f))
            }
                .filter { it.x in 0f..size.width }
                .firstOrNull { p -> p.y in 0f..size.height && labels.none { (it - p).getDistance() < radius * 2 } }
                ?: dot)
            labels += center
            val fill = if (selected == i) colors.primary else colors.secondary
            drawLine(fill, dot, center, 1.dp.toPx())
            drawCircle(fill, 3.dp.toPx(), dot)
            if (selected == i) {
                drawCircle(colors.surfaceContainerHigh, radius + 3.dp.toPx(), center)
                drawCircle(colors.primary, radius + 3.dp.toPx(), center, style = Stroke(1.5.dp.toPx()))
            }
            drawCircle(fill, radius, center)
            val text = measurer.measure((i + 1).toString(),
                label.copy(color = if (selected == i) colors.onPrimary else colors.onSecondary))
            drawText(text, topLeft = center - Offset(text.size.width / 2f, text.size.height / 2f))
        }
    }
    Text(stringResource(R.string.speaker_map_hint), style = MaterialTheme.typography.bodySmall,
        color = colors.onSurfaceVariant)
    Text(stringResource(R.string.speaker_distances), style = MaterialTheme.typography.labelLarge)
    Column(Modifier.selectableGroup()) {
        layout.names.forEachIndexed { i, name ->
            val active = i == selected
            val mm = layout.distance(selected, i)
            Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
                .background(if (active) colors.primaryContainer else androidx.compose.ui.graphics.Color.Transparent)
                .selectable(active, role = Role.RadioButton) { selected = i }
                .heightIn(min = 48.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(24.dp).background(if (active) colors.primary else colors.secondary, CircleShape),
                    contentAlignment = Alignment.Center) {
                    Text((i + 1).toString(), style = label, color = if (active) colors.onPrimary else colors.onSecondary)
                }
                val foreground = if (active) colors.onPrimaryContainer else colors.onSurface
                Text(if (i == local) stringResource(R.string.speaker_local, name) else name, Modifier.weight(1f),
                    color = foreground)
                Text(when {
                    active -> stringResource(R.string.speaker_origin)
                    mm < 50 -> stringResource(R.string.speaker_close)
                    mm < 1000 -> stringResource(R.string.speaker_cm, (mm / 10.0).roundToInt())
                    else -> stringResource(R.string.speaker_m, mm / 1000.0)
                }, color = if (active) foreground else colors.primary, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}
