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
import kotlinx.coroutines.delay
import android.os.SystemClock
import kotlin.math.atan2
import androidx.compose.runtime.*
import jp.linkserver.yajudrop.session.LogoFollower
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
        var follower by remember { mutableStateOf<LogoFollower?>(null) }
        fun resume() {
            app?.logo?.value = LogoPhase.resume(SystemClock.elapsedRealtime(), angle.floatValue)
        }
        LaunchedEffect(app) {
            app?.hub?.rotations?.collect { sample ->
                if (held.value) return@collect
                val value = sample.packet.angle ?: return@collect
                val now = SystemClock.elapsedRealtime()
                val age = sample.age(now) ?: return@collect
                val motion = follower ?: LogoFollower(angle.floatValue, now).also { follower = it }
                motion.update(value, sample.packet.released, now, age)
            }
        }
        LaunchedEffect(follower) {
            val motion = follower ?: return@LaunchedEffect
            while (follower === motion) {
                withFrameMillis {
                    if (follower !== motion) return@withFrameMillis
                    val now = SystemClock.elapsedRealtime()
                    angle.floatValue = motion.advance(now)
                    if (motion.finished(now)) {
                        resume()
                        follower = null
                    }
                }
            }
        }
        if (held.value) LaunchedEffect(app) {
            while (true) {
                delay(600)
                // A finger-up can precede cancellation of this effect by a frame.
                if (held.value) app?.hub?.rotate(angle.floatValue, false)
            }
        }
        LaunchedEffect(follower, held.value) {
            if (follower != null || held.value) return@LaunchedEffect
            val start = SystemClock.elapsedRealtime()
            val independent = LogoPhase(start)
            val first = withInfiniteAnimationFrameMillis { it }
            while (true) {
                withInfiniteAnimationFrameMillis { frame ->
                    if (!held.value && follower == null) angle.floatValue = clock?.degrees(SystemClock.elapsedRealtime())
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
                        if (follower == null) angle.floatValue = clock?.degrees(SystemClock.elapsedRealtime())
                            ?: angle.floatValue
                        follower = null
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
