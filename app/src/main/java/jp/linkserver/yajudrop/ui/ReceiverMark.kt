package jp.linkserver.yajudrop.ui

import android.os.Build
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import jp.linkserver.yajudrop.session.LogoPhase
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.colorResource

@Composable
internal fun ReceiverMark(spinning: Boolean, dynamic: Boolean, modifier: Modifier, phase: LogoPhase? = null) {
    val themed = dynamic && Build.VERSION.SDK_INT >= 31
    val left = if (themed) colorResource(android.R.color.system_accent2_400) else Color(0xFF979F9B)
    val right = if (themed) colorResource(android.R.color.system_accent3_200) else Color(0xFFC9BFB6)
    val bottom = if (themed) colorResource(android.R.color.system_neutral1_800) else Color(0xFF3E343F)
    val hub = if (themed) colorResource(android.R.color.system_accent1_500) else Color(0xFFA1736B)

    val rotation = if (spinning) {
        val clock by rememberUpdatedState(phase)
        val angle = remember { mutableFloatStateOf(phase?.degrees(android.os.SystemClock.elapsedRealtime()) ?: 0f) }
        LaunchedEffect(Unit) {
            val start = android.os.SystemClock.elapsedRealtime()
            val independent = LogoPhase(start)
            val first = withInfiniteAnimationFrameMillis { it }
            while (true) {
                withInfiniteAnimationFrameMillis { frame ->
                    angle.floatValue = clock?.degrees(android.os.SystemClock.elapsedRealtime())
                        ?: independent.degrees(start + (frame - first))
                }
            }
        }
        Modifier.graphicsLayer { rotationZ = angle.floatValue }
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
