package jp.linkserver.yajudrop.ui

import android.annotation.SuppressLint
import android.media.*
import android.os.SystemClock.elapsedRealtime
import androidx.compose.runtime.*
import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.YajuDrop
import jp.linkserver.yajudrop.session.*
import jp.linkserver.yajudrop.transfer.quickshare.*
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationSignal.Companion.BASELINE
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationSignal.Companion.CANCELLED
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationSignal.Companion.FAILED
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationSignal.Companion.LEVEL_CHECKS
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationSignal.Companion.RESULT
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationSignal.Companion.RUNS
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.random.Random
import kotlin.math.roundToInt

/** One foreground dialog owns the radio exchange, tone jobs and microphone. */
internal class SpeakerCalibration(private val link: OpenYjtnpTransport, private val app: YajuDrop,
    request: CalibrationRequest) {
    class Result(before: Int, after: Int, val complete: Boolean) {
        // Compute the displayed change from the same tenths shown in both rows.
        val beforeMs = (before * 10000.0 / SpeakerClock.RATE).roundToInt() / 10.0
        val afterMs = (after * 10000.0 / SpeakerClock.RATE).roundToInt() / 10.0
        val improved get() = beforeMs > afterMs
    }

    var count by mutableIntStateOf(1)
        private set
    var canStart by mutableStateOf(false)
        private set
    var step by mutableIntStateOf(0)
        private set
    var result by mutableStateOf<Result?>(null)
        private set
    var failed by mutableStateOf(false)
        private set
    var expired by mutableStateOf(false)
        private set

    private val id = Random.nextInt(1, Int.MAX_VALUE)
    private val opened = request.opened
    private val waiting = CalibrationLobby(id,
        if (request.invitedBy == null) opened else elapsedRealtime(), request.invitedBy)
    private val volume = CalibrationVolume(app.getSystemService(AudioManager::class.java))
    private var measurement: Job? = null
    private var stoppedByPeer = false
    private var host = 0
    private var members = emptyList<Int>()
    private var sync: LogoSync? = null
    private val commands = Channel<Pair<CalibrationSignal, Long>>(Channel.CONFLATED)
    private val confirmed = mutableSetOf<Int>()

    fun start() {
        if (host != 0 || !waiting.canStart) return
        members = waiting.peers
        host = id
    }

    fun pause() {
        // Stop before the activity loses foreground access to media volume.
        expired = true
        measurement?.cancel()
        // The measurement's use block also restores the level on teardown.
        runCatching { volume.close() }.onFailure { linkTrace { "calibration volume restore pending" } }
    }

    private fun receive(packet: CalibrationSignal, scanned: Long) {
        if (packet.sender == id) return
        if (host == 0) {
            if (packet.step == 0) {
                waiting.see(packet, scanned)
                return
            }
            if (!waiting.accepts(packet)) return
            host = packet.host
            members = packet.slots.keys.toList()
        }
        if (packet.host != host) return
        if ((packet.step == FAILED || packet.step == CANCELLED) && step in 1 until RESULT) {
            if (host == id && packet.sender in members ||
                packet.sender == host && packet.slots.keys.toList() == members) {
                stoppedByPeer = true
                expired = packet.step == CANCELLED
                measurement?.cancel()
            }
            return
        }
        if (host == id) {
            if (packet.sender !in members || packet.step != step) return
            if (step == RESULT) confirmed += packet.sender
            else sync?.let { it.receive(LogoSignal(it.token, packet.millis, packet.sender), scanned) }
        } else if (packet.sender == host && packet.slots.keys.toList() == members) {
            if (packet.step > step) commands.trySend(packet to scanned)
            else if (packet.step == step) sync?.receive(packet.signal(), scanned)
        }
    }

    suspend fun run() = coroutineScope {
        val listener = launch { link.calibration.collect { (packet, scanned) -> receive(packet, scanned) } }
        try {
            while (host == 0) {
                val now = elapsedRealtime()
                if (!waiting.active(now)) {
                    expired = true
                    return@coroutineScope
                }
                count = waiting.count
                canStart = waiting.canStart
                link.calibrate(waiting.announcement(now, app.prefs.options.value.alias))
                delay(150)
            }
            volume.use {
                coroutineScope {
                    measurement = coroutineContext.job
                    if (host == id) lead() else follow()
                }
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            linkTrace { "calibration stopped type=${e.javaClass.simpleName}" }
            failed = !expired
        } finally {
            listener.cancel()
            if (host != 0 && step in 1 until RESULT && (host == id || !stoppedByPeer)) {
                val slots = if (host == id) members.associateWith { 0 } else emptyMap()
                link.abortCalibration(CalibrationSignal(id, host, if (failed) FAILED else CANCELLED, slots = slots))
            } else link.calibrate(null)
        }
    }

    private fun CalibrationSignal.signal() = LogoSignal(step, millis, replies = replies)

    private suspend fun sound(clock: LogoSync, frames: Int, slots: Map<Int, Int>, gain: Int,
        gains: Map<Int, Int> = emptyMap()) = coroutineScope {
        sync = clock
        val slot = if (host == id) 0 else members.indexOf(id) + 1
        val age = if (host == id) (clock.start - opened).toInt() else 0
        val round = step
        val audio = async {
            playLogoAudio(app, clock, frames + slot * SpeakerTest.STEP, R.raw.calibration_tone, gain) {
                volume.prepare(round, gain)
            }
        }
        try {
            while (true) {
                val signal = clock.signal(elapsedRealtime()) ?: break
                link.calibrate(CalibrationSignal(id, host, step, signal.millis, slots, signal.replies,
                    age = age, gains = gains))
                delay(8)
            }
        } finally {
            sync = null
            link.calibrate(null)
        }
        audio.await()
    }

    private suspend fun lead() {
        val speakers = listOf(id) + members
        var adjustments = speakers.associateWith { 0 }
        var gains = speakers.associateWith { 60 }
        suspend fun capture(): SpeakerTest.Capture? = coroutineScope {
            step++
            val clock = LogoSync.lead(elapsedRealtime())
            val mic = async(Dispatchers.IO) { listen(clock.start, speakers.size) }
            sound(clock, adjustments.getValue(id), adjustments - id, gains.getValue(id), gains - id)
            val row = mic.await()
            linkTrace { "calibration step=$step gains=${gains.values} offsets=${row?.offsets} levels=${row?.levels}" }
            row
        }
        // The second pass checks the level after adjustment.
        var checked = false
        repeat(LEVEL_CHECKS) {
            val row = capture()
            if (row != null) {
                checked = true
                gains = speakers.mapIndexed { i, key -> key to row.levels[i].adjustedGain(gains.getValue(key)) }.toMap()
            } else if (!checked) gains = speakers.associateWith { 100 }
        }
        check(checked)
        suspend fun measure(): List<List<Int>> {
            val rows = mutableListOf<List<Int>>()
            repeat(RUNS) {
                val row = capture()
                if (row != null && row.levels.none { it.clipped }) rows += row.offsets
            }
            check(rows.size > RUNS / 2)
            return rows
        }
        val baseline = measure()
        adjustments = speakers.zip(SpeakerTest.corrections(baseline)).toMap()
        val before = SpeakerTest.spread(baseline)
        val after = SpeakerTest.spread(measure())
        volume.close()
        step = RESULT
        val summary = CalibrationSignal(id, id, RESULT, slots = adjustments - id, before = before, after = after)
        withTimeoutOrNull(4500) {
            while (confirmed.size < members.size) {
                link.calibrate(summary)
                delay(120)
            }
        }
        finish(summary, adjustments.getValue(id), confirmed.size == members.size)
    }

    private suspend fun follow() {
        var previous: LogoSync? = null
        var lastDeadline = 0
        var correction: Int? = null
        var heard = 0
        while (true) {
            val (packet, scanned) = withTimeout(12_000) { commands.receive() }
            if (packet.step <= step) continue
            step = packet.step
            check(step != FAILED)
            val frames = packet.slots.getValue(id)
            if (step == RESULT) {
                volume.close()
                check(heard > RUNS / 2 && frames == correction)
                repeat(10) {
                    link.calibrate(CalibrationSignal(id, host, RESULT))
                    delay(120)
                }
                finish(packet, frames, true)
                return
            }
            if (packet.millis <= elapsedRealtime() - scanned) continue
            if (step <= BASELINE) check(frames == 0)
            else {
                check(correction == null || correction == frames)
                correction = frames
                heard++
            }
            val clock = LogoSync.follow(packet.signal(), scanned, id)
            previous?.let { clock.continueFrom(it, packet.age.toLong() - lastDeadline) }
            sound(clock, frames, emptyMap(), packet.gains.getValue(id))
            previous = clock
            lastDeadline = packet.age
        }
    }

    private fun finish(packet: CalibrationSignal, correction: Int, complete: Boolean) {
        val measurement = Result(packet.before, packet.after, complete)
        if (measurement.improved) app.prefs.setSpeakerCorrection(correction)
        result = measurement
    }
}

@SuppressLint("MissingPermission")
private suspend fun listen(start: Long, count: Int): SpeakerTest.Capture? {
    val rate = SpeakerClock.RATE
    val format = AudioFormat.CHANNEL_IN_MONO
    val pcm = AudioFormat.ENCODING_PCM_16BIT
    val buffer = ShortArray(((SpeakerTest.at(count - 1) + 950) * rate / 1000).toInt())
    delay(start - elapsedRealtime() - 200)
    val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, format, pcm,
        maxOf(rate, AudioRecord.getMinBufferSize(rate, format, pcm)))
    try {
        mic.startRecording()
        var n = 0
        while (n < buffer.size) {
            currentCoroutineContext().ensureActive()
            val read = mic.read(buffer, n, minOf(2400, buffer.size - n))
            check(read > 0)
            n += read
        }
        check(mic.routedDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_MIC)
        mic.stop()
        return SpeakerTest.capture(buffer, count)
    } finally {
        mic.release()
        buffer.fill(0)
    }
}
