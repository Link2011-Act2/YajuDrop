package jp.linkserver.yajudrop.ui

import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.SystemClock.elapsedRealtime
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND
import android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.*
import androidx.compose.ui.zIndex
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.YajuDrop
import jp.linkserver.yajudrop.session.LogoSync
import jp.linkserver.yajudrop.session.LogoTaps
import jp.linkserver.yajudrop.transfer.quickshare.linkTrace
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

@Composable
internal fun logoTaps(app: YajuDrop, reduced: Boolean): Modifier {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    if (lifecycle != Lifecycle.State.RESUMED) return Modifier
    val window = LocalWindowInfo.current
    var movie by remember { mutableStateOf<LogoSync?>(null) }
    val scope = rememberCoroutineScope()
    fun start(sync: LogoSync) {
        movie = sync
        // Send the first countdown/probe before composing the dialog and preparing
        // the decoders. A brief scan window may be our only chance to get a reply.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                while (movie === sync) {
                    val signal = sync.signal(elapsedRealtime()) ?: break
                    app.hub.show(signal)
                    delay(8)
                }
            } finally {
                app.hub.show(null)
            }
        }
    }
    var lastToken by remember { mutableStateOf<Int?>(null) }
    var taps by remember(movie) { mutableIntStateOf(0) }
    val scale by animateFloatAsState(1f + .035f * taps,
        if (reduced) snap() else spring(dampingRatio = .58f, stiffness = 620f), label = "logo taps")
    LaunchedEffect(taps) {
        if (taps > 0) {
            delay(LogoTaps.GAP)
            taps = 0
        }
    }
    LaunchedEffect(app) {
        app.hub.playback.collect { (signal, scanned) ->
            val current = movie
            if (current != null) current.receive(signal, scanned)
            else if (signal.probe == 0 && signal.token != lastToken && window.isWindowFocused &&
                signal.millis > elapsedRealtime() - scanned && app.hub.incoming.value == null) {
                start(LogoSync.follow(signal, scanned))
            }
        }
    }
    movie?.let { sync ->
        LogoMovie(sync, app) {
            lastToken = sync.token
            movie = null
        }
    }
    return Modifier.zIndex(1f).pointerInput(movie) {
        if (movie != null) return@pointerInput
        val counter = LogoTaps()
        val fingers = mutableMapOf<PointerId, PointerInputChange>()
        awaitPointerEventScope {
            while (true) {
                for (change in awaitPointerEvent().changes) {
                    if (change.changedToDown()) {
                        // Overlapping taps must not turn into one continuous long press.
                        if (fingers.isNotEmpty()) change.consume()
                        fingers[change.id] = change
                        continue
                    }
                    val down = fingers[change.id] ?: continue
                    if (change.isConsumed || change.uptimeMillis - down.uptimeMillis > LogoTaps.GAP ||
                        (change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                        fingers.remove(change.id)
                    } else if (change.changedToUp()) {
                        fingers.remove(change.id)
                        taps = counter.tap(change.uptimeMillis)
                        if (taps == LogoTaps.TARGET) {
                            start(LogoSync.lead(elapsedRealtime()))
                            return@awaitPointerEventScope
                        }
                    }
                }
            }
        }
    }.graphicsLayer { scaleX = scale; scaleY = scale }
}

@Composable
private fun LogoMovie(sync: LogoSync, app: YajuDrop, close: () -> Unit) {
    Dialog(onDismissRequest = {}, properties = DialogProperties(dismissOnBackPress = false,
        dismissOnClickOutside = false, usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val view = LocalView.current
        val window = (view.parent as DialogWindowProvider).window
        val context = LocalContext.current
        val surface = remember { SurfaceView(context).apply { keepScreenOn = true } }
        val player = remember(sync) { MediaPlayer() }
        var prepared by remember { mutableStateOf(false) }
        var playing by remember { mutableStateOf(false) }
        val visible = sync.leader || playing
        LaunchedEffect(visible) {
            // Older floating dialog windows can leave space outside the Compose root.
            window.setLayout(MATCH_PARENT, MATCH_PARENT)
            window.setBackgroundDrawableResource(android.R.color.black)
            window.addFlags(FLAG_DIM_BEHIND)
            window.setDimAmount(if (visible) 1f else 0f)
            window.attributes = window.attributes.apply { alpha = if (visible) 1f else 0f }
            if (visible) {
                window.clearFlags(FLAG_NOT_TOUCHABLE)
                WindowCompat.getInsetsController(window, view).hide(WindowInsetsCompat.Type.systemBars())
            } else window.addFlags(FLAG_NOT_TOUCHABLE)
        }
        DisposableEffect(player) {
            player.setOnErrorListener { _, _, _ -> close(); true }
            player.setOnCompletionListener { close() }
            player.setOnPreparedListener { prepared = true }
            val callback = object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) = player.setDisplay(holder)
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) = Unit
                override fun surfaceDestroyed(holder: SurfaceHolder) = player.setDisplay(null)
            }
            surface.holder.addCallback(callback)
            if (surface.holder.surface.isValid) player.setDisplay(surface.holder)
            runCatching {
                player.setVolume(0f, 0f)
                app.resources.openRawResourceFd(R.raw.inmu_king).use { player.setDataSource(it) }
                player.prepareAsync()
            }.onFailure { close() }
            onDispose {
                surface.holder.removeCallback(callback)
                player.release()
            }
        }
        LaunchedEffect(player) {
            try {
                playLogoAudio(context, sync, app.prefs.speakerCorrection.value)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                linkTrace { "logo speaker fallback type=${e.javaClass.simpleName}" }
                player.setVolume(1f, 1f)
            }
        }
        LaunchedEffect(sync) {
            while (true) {
                val remaining = sync.start - elapsedRealtime()
                if (remaining <= 0) break
                delay(minOf(remaining, 80))
            }
            linkTrace { "logo movie reveal roundTripMs=${sync.roundTrip}" }
            playing = true
            delay(1_500)
            if (!prepared) close()
        }
        LaunchedEffect(prepared) {
            if (!prepared) return@LaunchedEffect
            try {
                delay(sync.start - PREROLL - elapsedRealtime() - 120)
                val late = elapsedRealtime() - sync.start + PREROLL
                if (late > 80) player.seekTo(late, MediaPlayer.SEEK_CLOSEST)
                player.start()
                var speed = 1f
                delay(300)
                var nextTrace = PREROLL
                while (true) {
                    if (!player.isPlaying) break
                    val target = elapsedRealtime() - sync.start + PREROLL
                    val position = player.currentPosition
                    if (playing && position >= PREROLL) app.prefs.unlockCalibration()
                    val error = target - position
                    val warming = target < PREROLL - 180
                    if (target >= nextTrace) {
                        linkTrace { "logo movie positionMs=${target - PREROLL} driftMs=$error" }
                        nextTrace += 5_000
                    }
                    if (!warming && abs(error) > 250) {
                        player.seekTo(target, MediaPlayer.SEEK_CLOSEST)
                    } else {
                        val next = when {
                            abs(error) <= 5 -> 1f
                            warming -> 1f + (error / 320f).coerceIn(-.4f, .8f)
                            else -> 1f + (error / 1000f).coerceIn(-.05f, .05f)
                        }
                        if (next != speed) {
                            player.playbackParams = PlaybackParams().setSpeed(next).setPitch(1f)
                            speed = next
                        }
                    }
                    delay(if (target < PREROLL) 100 else 500)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: IllegalArgumentException) {
                close()
            } catch (_: IllegalStateException) {
                close()
            }
        }
        Box(Modifier.fillMaxSize().background(Color.Black).testTag("logo-movie"),
            contentAlignment = Alignment.Center) {
            AndroidView(factory = { surface }, modifier = Modifier.aspectRatio(16f / 9f))
        }
    }
}
