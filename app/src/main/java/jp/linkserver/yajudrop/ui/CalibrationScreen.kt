package jp.linkserver.yajudrop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import jp.linkserver.pyrite.screen.PyriteBackButton
import jp.linkserver.pyrite.screen.PyriteScreenScaffold
import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.session.CalibrationReport
import jp.linkserver.yajudrop.session.SpeakerClock
import kotlin.math.abs

@Composable
internal fun CalibrationScreen(correction: Int, report: CalibrationReport?, back: () -> Unit,
    reset: () -> Unit, start: (Boolean) -> Unit) {
    PyriteScreenScaffold(stringResource(R.string.calibration),
        navigationIcon = { PyriteBackButton(back, stringResource(R.string.back)) }
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            val controls: @Composable () -> Unit = {
                CorrectionPanel(correction, report != null, reset)
                Spacer(Modifier.height(16.dp))
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    MeasurementAction(false) { start(false) }
                    MeasurementAction(true) { start(true) }
                }
            }
            val scroll = rememberScrollState()
            if (maxWidth >= 800.dp) {
                Row(Modifier.widthIn(max = 1100.dp).fillMaxWidth().verticalScroll(scroll).padding(24.dp),
                    horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    Column(Modifier.weight(1f)) { controls() }
                    Column(Modifier.weight(1f)) { LastMeasurement(report) }
                }
            } else {
                Column(Modifier.widthIn(max = 600.dp).fillMaxWidth().verticalScroll(scroll).padding(16.dp)) {
                    controls()
                    Spacer(Modifier.height(24.dp))
                    LastMeasurement(report)
                }
            }
        }
    }
}

@Composable
private fun CorrectionPanel(frames: Int, hasReport: Boolean, reset: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.primaryContainer,
        contentColor = colors.onPrimaryContainer) {
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, top = 8.dp, bottom = 20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.speaker_current), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(reset, enabled = frames != 0 || hasReport,
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.onPrimaryContainer)) {
                    Text(stringResource(R.string.speaker_reset))
                }
            }
            val ms = frames * 1000.0 / SpeakerClock.RATE
            Row(Modifier.semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.speaker_offset, abs(ms)), Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Medium,
                    maxLines = 1, autoSize = TextAutoSize.StepBased(18.sp, 36.sp))
                Text(stringResource(when {
                    frames < 0 -> R.string.speaker_early
                    frames > 0 -> R.string.speaker_late
                    else -> R.string.speaker_off
                }), style = MaterialTheme.typography.bodyMedium)
            }
            CorrectionScale(ms)
        }
    }
}

@Composable
private fun CorrectionScale(ms: Double) {
    // Keep small corrections legible without clipping the ±80 ms limit.
    val span = when {
        abs(ms) <= 10 -> 10
        abs(ms) <= 20 -> 20
        abs(ms) <= 40 -> 40
        else -> 80
    }
    val ink = LocalContentColor.current
    val paper = MaterialTheme.colorScheme.primaryContainer
    Canvas(Modifier.fillMaxWidth().padding(top = 10.dp, start = 6.dp, end = 6.dp).height(32.dp)) {
        val point = center.x * (1f + (ms / span).toFloat())
        val muted = ink.copy(alpha = .38f)
        drawLine(muted, Offset(0f, center.y), Offset(size.width, center.y), 1.dp.toPx())
        for (i in -10..10) {
            val x = center.x + center.x * i / 10f
            val half = when {
                i == 0 -> 12.dp
                i % 5 == 0 -> 8.dp
                else -> 4.dp
            }.toPx()
            drawLine(if (i == 0) ink else muted, Offset(x, center.y - half), Offset(x, center.y + half),
                1.5.dp.toPx(), StrokeCap.Round)
        }
        val marker = Offset(point, center.y)
        drawLine(ink, center, marker, 4.dp.toPx(), StrokeCap.Round)
        drawCircle(paper, 8.dp.toPx(), marker)
        drawCircle(ink, 6.dp.toPx(), marker)
    }
    Box(Modifier.fillMaxWidth()) {
        val style = MaterialTheme.typography.labelMedium
        Text(stringResource(R.string.speaker_scale_min, span), Modifier.align(Alignment.CenterStart), style = style)
        Text("0", Modifier.align(Alignment.Center), style = style)
        Text(stringResource(R.string.speaker_scale_max, span), Modifier.align(Alignment.CenterEnd), style = style)
    }
}

@Composable
internal fun SoundWave(modifier: Modifier) {
    val color = LocalContentColor.current
    Canvas(modifier) {
        val bars = listOf(2, 6, 9, 4, 7, 2)
        val gap = size.width / bars.size
        bars.forEachIndexed { i, height ->
            val x = (i + .5f) * gap
            val half = height * size.height / 24f
            drawLine(color,
                Offset(x, center.y - half), Offset(x, center.y + half), gap * .55f, StrokeCap.Round)
        }
    }
}

@Composable
private fun MeasurementAction(advanced: Boolean, start: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.large
    val corner = MaterialTheme.shapes.extraSmall.topStart
    Surface(onClick = start, modifier = Modifier.fillMaxWidth().semantics { role = Role.Button },
        shape = if (advanced) shape.copy(topStart = corner, topEnd = corner)
            else shape.copy(bottomStart = corner, bottomEnd = corner),
        color = colors.surfaceContainer) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Surface(Modifier.size(42.dp), shape = CircleShape,
                color = if (advanced) colors.secondaryContainer else colors.primary) {
                Box(contentAlignment = Alignment.Center) {
                    if (advanced) SoundWave(Modifier.size(22.dp))
                    else Icon(Icons.Default.PlayArrow, null)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(if (advanced) R.string.speaker_advanced else R.string.speaker_start),
                    style = MaterialTheme.typography.titleMedium)
                Text(stringResource(if (advanced) R.string.speaker_advanced_hint else R.string.speaker_sync_hint),
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun LastMeasurement(report: CalibrationReport?) {
    val colors = MaterialTheme.colorScheme
    Text(stringResource(R.string.speaker_last), Modifier.padding(start = 6.dp, bottom = 10.dp),
        style = MaterialTheme.typography.titleMedium)
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = colors.surfaceContainer) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (report == null) {
                Text(stringResource(R.string.speaker_empty), color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium)
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(if (report.layout == null) R.string.speaker_basic_mode else R.string.speaker_advanced_mode),
                        style = MaterialTheme.typography.labelLarge, color = colors.primary)
                    Text(stringResource(R.string.speaker_date, report.time),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                CalibrationResult(report)
            }
        }
    }
}

@Composable
internal fun CalibrationResult(report: CalibrationReport) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        @Composable fun Reading(label: Int, ms: Double, highlight: Boolean) {
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(label), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                Text(stringResource(R.string.speaker_ms, ms), style = MaterialTheme.typography.titleLarge,
                    color = if (highlight) colors.primary else colors.onSurface, fontWeight = FontWeight.Medium,
                    maxLines = 1, autoSize = TextAutoSize.StepBased(13.sp, 22.sp))
            }
        }
        Reading(R.string.speaker_before, report.beforeMs, false)
        Icon(Icons.AutoMirrored.Filled.ArrowForward, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
        Reading(R.string.speaker_after, report.afterMs, report.improved)
    }
    if (report.improved) {
        Text(stringResource(R.string.speaker_gain, report.beforeMs - report.afterMs),
            Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
            color = colors.primary, style = MaterialTheme.typography.titleMedium)
    } else Text(stringResource(R.string.speaker_no_gain), style = MaterialTheme.typography.bodyMedium)
    if (!report.complete) Text(stringResource(R.string.speaker_partial))
    report.layout?.let { SpeakerMap(it, report.localIndex) }
}
