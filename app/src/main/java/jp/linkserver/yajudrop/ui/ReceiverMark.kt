package jp.linkserver.yajudrop.ui

import android.os.Build
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import jp.linkserver.yajudrop.YajuDrop
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.delay
import android.os.SystemClock
import kotlin.math.atan2
import androidx.compose.runtime.*
import jp.linkserver.yajudrop.session.LogoPhase
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.colorResource

@Composable
internal fun ReceiverMark(spinning: Boolean, dynamic: Boolean, modifier: Modifier, phase: LogoPhase? = null, app: YajuDrop? = null) {
    val themed = dynamic && Build.VERSION.SDK_INT >= 31
    val left = if (themed) colorResource(android.R.color.system_accent2_400) else Color(0xFF979F9B)
    val right = if (themed) colorResource(android.R.color.system_accent3_200) else Color(0xFFC9BFB6)
    val bottom = if (themed) colorResource(android.R.color.system_neutral1_800) else Color(0xFF3E343F)
    val hub = if (themed) colorResource(android.R.color.system_accent1_500) else Color(0xFFA1736B)

    val rotation = if (spinning) {
        val clock by rememberUpdatedState(phase)
        val angle = remember { mutableFloatStateOf(phase?.degrees(SystemClock.elapsedRealtime()) ?: 0f) }
        val held = remember { mutableStateOf(false) }
        val following = remember { mutableStateOf(false) }
        fun resume() {
            app?.logo?.value = LogoPhase.resume(SystemClock.elapsedRealtime(), angle.floatValue)
        }
        LaunchedEffect(app) {
            app?.hub?.rotations?.collectLatest { sample ->
                if (held.value) return@collectLatest
                val value = sample.angle ?: return@collectLatest
                val target = if (sample.released) {
                    val elapsed = sample.releaseDelay(System.currentTimeMillis())
                    value + (elapsed + 75) * 360f / LogoPhase.PERIOD
                } else value
                following.value = true
                val from = angle.floatValue
                val delta = (target - from + 180f).mod(360f) - 180f
                animate(0f, 1f, animationSpec = tween(75, easing = LinearEasing)) { fraction, _ ->
                    if (!held.value && following.value) angle.floatValue = from + delta * fraction
                }
                if (!sample.released) delay(1300)
                if (!held.value && following.value) resume()
                following.value = false
            }
        }
        if (held.value) LaunchedEffect(app) {
            while (true) {
                delay(600)
                app?.hub?.rotate(angle.floatValue, false)
            }
        }
        LaunchedEffect(Unit) {
            val start = SystemClock.elapsedRealtime()
            val independent = LogoPhase(start)
            val first = withInfiniteAnimationFrameMillis { it }
            while (true) {
                withInfiniteAnimationFrameMillis { frame ->
                    if (!held.value && !following.value) angle.floatValue = clock?.degrees(SystemClock.elapsedRealtime())
                        ?: independent.degrees(start + (frame - first))
                }
            }
        }
        val haptic = LocalHapticFeedback.current
        val gesture = if (app == null) Modifier else Modifier.pointerInput(app, haptic) {
            fun finish() {
                if (!held.value) return
                resume()
                app.hub.rotate(angle.floatValue, true)
                held.value = false
            }
            fun bearing(v: Offset) = atan2(v.y, v.x)
            try {
                detectDragGesturesAfterLongPress(
                    onDragStart = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        // Sample at touch time, even if automatic animation frames were paused.
                        if (!following.value) angle.floatValue = clock?.degrees(SystemClock.elapsedRealtime())
                            ?: angle.floatValue
                        following.value = false
                        held.value = true
                        app.hub.rotate(angle.floatValue, false)
                    },
                    onDragCancel = ::finish,
                    onDragEnd = ::finish
                ) { change, movement ->
                    change.consume()
                    val point = change.position - Offset(size.width / 2f, size.height / 2f)
                    val previous = point - movement
                    val deadZone = minOf(size.width, size.height) * .08f
                    if (point.getDistance() > deadZone && previous.getDistance() > deadZone) {
                        val delta = (bearing(point) - bearing(previous)) * 180f / kotlin.math.PI.toFloat()
                        angle.floatValue = (angle.floatValue + delta).mod(360f)
                        app.hub.rotate(angle.floatValue, false)
                    }
                }
            } finally { finish() }
        }
        gesture.graphicsLayer { rotationZ = angle.floatValue }
    } else Modifier

    // ドキュメント.svg: the circular clip has radius 360, the hub 180.
    // The lower sector meets the outer circle on rays with slope ±1/2.
    Canvas(modifier.then(rotation)) {
        drawCircle(right)
        drawArc(left, 90f, 180f, useCenter = true)
        drawArc(bottom, 26.56505f, 126.8699f, useCenter = true)
        drawCircle(hub, radius = size.minDimension / 4f)
    }
}
