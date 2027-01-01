package jp.linkserver.yajudrop.ui

import android.annotation.SuppressLint
import android.media.*
import android.os.SystemClock.elapsedRealtime
import androidx.compose.runtime.*
import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.YajuDrop
import jp.linkserver.yajudrop.data.utf8Prefix
import jp.linkserver.yajudrop.session.*
import jp.linkserver.yajudrop.transfer.quickshare.*
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationSignal.Companion.CANCELLED
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationSignal.Companion.FAILED
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationSignal.Companion.LEVEL_CHECKS
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationSignal.Companion.RESULT
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationSignal.Companion.RUNS
import kotlinx.coroutines.*
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationPhase.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlin.random.Random

/** One foreground dialog owns the radio exchange, tone jobs and microphone. */
internal class SpeakerCalibration(link: OpenYjtnpTransport, private val app: YajuDrop,
    request: CalibrationRequest) {
    var count by mutableIntStateOf(1)
        private set
    var canStart by mutableStateOf(false)
        private set
    var step by mutableIntStateOf(0)
        private set
    var progress by mutableIntStateOf(0)
        private set
    var result by mutableStateOf<CalibrationReport?>(null)
        private set
    var failed by mutableStateOf(false)
        private set
    var expired by mutableStateOf(false)
        private set

    private val id = Random.nextInt(1, Int.MAX_VALUE)
    private val opened = request.opened
    private val advanced = request.advanced
    private val waiting = CalibrationLobby(id,
        if (request.invitedBy == null) opened else elapsedRealtime(), request.invitedBy, advanced)
    private val volume = CalibrationVolume(app.getSystemService(AudioManager::class.java))
    private var measurement: Job? = null
    private var stoppedByPeer = false
    private var host = 0
    private var members = emptyList<Int>()
    private var sync: LogoSync? = null
    private val links = MutableStateFlow<OpenYjtnpTransport?>(link)
    private var channel: CalibrationChannel? = null
    private var barrier: CalibrationBarrier? = null
    private var guest: CalibrationGuest? = null
    private var attempt = 0
    private var committing = false
    var reconnecting by mutableStateOf(false)
        private set
    var disconnected by mutableStateOf(false)
        private set

    fun bind(link: OpenYjtnpTransport?) {
        if (link !== links.value) links.value?.calibrate(null)
        links.value = link
    }

    private fun control(signal: CalibrationSignal) {
        val message = if (host == id) signal.copy(endpoint = channel?.endpoint) else signal
        channel?.publish(message)
        links.value?.calibrate(message)
    }

    private fun checkWait(since: Long, limit: Long = 60_000) {
        val elapsed = elapsedRealtime() - since
        reconnecting = elapsed > 2000
        if (elapsed > 8000) links.value?.refreshCalibrationScan()
        if (elapsed > limit) {
            disconnected = true
            error("Calibration timed out")
        }
    }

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
        if (packet.sender == id || packet.advanced != advanced) return
        if (host == 0) {
            if (packet.step == 0 || packet.step == CANCELLED) {
                waiting.see(packet, scanned)
                return
            }
            if (!waiting.accepts(packet)) return
            host = packet.host
            members = packet.slots.keys.toList()
            guest = CalibrationGuest(id, host, members)
        }
        if (packet.host != host) return
        if ((packet.step == FAILED || packet.step == CANCELLED) && !committing && step in 1..RESULT) {
            if (host == id && packet.sender in members ||
                packet.sender == host && packet.slots.keys.toList() == members) {
                stoppedByPeer = true
                expired = packet.step == CANCELLED
                measurement?.cancel()
            }
            return
        }
        if (host == id) {
            if (packet.sender !in members || packet.step != step || packet.attempt != attempt) return
            if (packet.phase == TONE) {
                sync?.let { it.receive(LogoSignal(it.token, packet.millis, packet.sender), scanned) }
            } else barrier?.receive(packet)
        } else if (packet.sender == host && packet.slots.keys.toList() == members) {
            val follower = guest ?: return
            if (packet.phase == TONE && packet.step == step && packet.attempt == attempt && sync != null) {
                sync?.receive(packet.signal(), scanned)
            } else {
                follower.receive(packet, scanned)
                if (packet.attempt == follower.plan?.attempt && packet.endpoint != null)
                    channel?.remote = packet.endpoint
            }
        }
    }

    suspend fun run() = coroutineScope {
        val listener = launch {
            links.collectLatest { link ->
                link?.calibration?.collect { (packet, scanned) -> receive(packet, scanned) }
            }
        }
        try {
            while (host == 0) {
                val now = elapsedRealtime()
                if (!waiting.active(now)) {
                    disconnected = true
                    error("Invitation expired")
                }
                if (waiting.awaitingHost(now)) links.value?.refreshCalibrationScan()
                count = waiting.count
                canStart = waiting.canStart
                links.value?.calibrate(waiting.announcement(now, app.prefs.options.value.alias))
                delay(150)
            }
            count = members.size + 1
            val control = launch {
                links.collectLatest { link ->
                    if (link == null) return@collectLatest
                    val path = link.calibrationChannel()
                    channel = path
                    path.remote = guest?.plan?.endpoint
                    try {
                        path.run(host, id, members, ::receive)
                    } finally {
                        channel = null
                    }
                }
            }
            try {
                volume.use {
                    coroutineScope {
                        measurement = coroutineContext.job
                        if (host == id) lead() else follow()
                    }
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                // Give connected guests a chance to collect a failure before
                // tearing down the control socket. BLE repeats it after close.
                if (host == id && !expired && !committing && step in 1..RESULT) {
                    val failure = CalibrationSignal(id, host, FAILED, slots = members.associateWith { 0 },
                        phase = READY, attempt = attempt, advanced = advanced)
                    repeat(5) { control(failure); delay(100) }
                }
                throw e
            } finally {
                control.cancel()
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            linkTrace { "calibration stopped type=${e.javaClass.simpleName}" }
            failed = !expired
        } finally {
            listener.cancel()
            if (host == 0 && waiting.host != id) {
                links.value?.abortCalibration(CalibrationSignal(id, waiting.host, CANCELLED, advanced = advanced))
            } else if (host != 0 && step in 1..RESULT && !committing && (host == id || !stoppedByPeer)) {
                val slots = if (host == id) members.associateWith { 0 } else emptyMap()
                links.value?.abortCalibration(CalibrationSignal(id, host, if (failed) FAILED else CANCELLED,
                    slots = slots, advanced = advanced))
            } else links.value?.calibrate(null)
        }
    }

    private fun CalibrationSignal.signal() = LogoSignal(step, millis, replies = replies)

    private suspend fun sound(clock: LogoSync, frames: Int, slots: Map<Int, Int>, gain: Int,
        gains: Map<Int, Int> = emptyMap()) = coroutineScope {
        sync = clock
        channel?.publish(null)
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
                val now = elapsedRealtime()
                val signal = clock.signal(now) ?: break
                val packet = CalibrationSignal(id, host, step, signal.millis, slots, signal.replies,
                    age = age, gains = gains, attempt = attempt, advanced = advanced)
                channel?.publish(packet, now)
                links.value?.calibrate(packet)
                delay(8)
            }
        } finally {
            sync = null
            channel?.publish(null)
            links.value?.calibrate(null)
        }
        audio.await()
    }

    private suspend fun lead() {
        val speakers = listOf(id) + members
        val names = if (advanced) (listOf(app.prefs.options.value.alias) + waiting.names).map {
            it.utf8Prefix(CalibrationSignal.nameBytes(speakers.size)).trim()
        } else emptyList()
        val takes = mutableListOf<AcousticRanging.Take>()
        var layout: SpeakerLayout? = null
        var adjustments = speakers.associateWith { 0 }
        var gains = speakers.associateWith { 60 }
        var allHeard = false
        suspend fun capture(retry: Boolean = false): SpeakerTest.Capture? {
            if (!retry) step++
            var missed = 0
            while (true) {
                val plan = CalibrationSignal(id, id, step, slots = adjustments - id, gains = gains - id,
                    phase = READY, attempt = ++attempt, advanced = advanced)
                val round = prepare(plan)
                val row = coroutineScope {
                    val clock = LogoSync.lead(elapsedRealtime())
                    val mic = async(Dispatchers.IO) { listen(clock.start, speakers.size, advanced) }
                    sound(clock, adjustments.getValue(id), plan.slots, gains.getValue(id), plan.gains)
                    mic.await()
                }
                // A lost countdown invalidates the entire take, never just one speaker.
                val poll = plan.copy(phase = POLL)
                val waitingSince = elapsedRealtime()
                while (!round.complete && !round.missed) {
                    checkWait(waitingSince)
                    control(poll)
                    delay(100)
                }
                reconnecting = false
                if (round.missed) {
                    if (++missed >= 3) {
                        disconnected = true
                        error("Repeated missed cues")
                    }
                    linkTrace { "calibration retry step=$step" }
                    continue
                }
                if (advanced) {
                    val observations = listOf(row.usableOffsets()) + round.observations()
                    allHeard = observations.all { it.isNotEmpty() }
                    val take = AcousticRanging.take(observations)
                    linkTrace { "calibration ranging step=$step heard=${observations.count { it.isNotEmpty() }}" }
                    if (take != null) takes += take
                    return row
                }
                linkTrace { "calibration step=$step gains=${gains.values} offsets=${row?.offsets} levels=${row?.levels}" }
                return row
            }
        }
        // The second pass checks the level after adjustment.
        var checked = false
        repeat(LEVEL_CHECKS) {
            val row = capture()
            if (row != null) {
                checked = true
                // Once all microphones hear clean sweeps, tuning for just the
                // host can overload a nearby microphone or lose a distant one.
                // 100 requests another hardware volume step, 99 holds the level.
                gains = if (allHeard) gains.mapValues { minOf(it.value, 99) }
                    else speakers.mapIndexed { i, key -> key to row.levels[i].adjustedGain(gains.getValue(key)) }.toMap()
            } else if (!checked) gains = speakers.associateWith { 100 }
        }
        check(checked)
        suspend fun measure(): List<List<Int>> {
            val rows = mutableListOf<List<Int>>()
            val first = takes.size
            repeat(RUNS) {
                val row = capture()
                if (!advanced && row != null && row.levels.none { it.clipped }) rows += row.offsets
            }
            if (advanced) {
                // The volume checks also measure distance. Freeze the geometry
                // for both timing passes so a change in distance cannot look like a gain.
                // Repeat only the last slot of this pass, with a new attempt ID.
                // A missing observation does not send anyone back to the lobby.
                for (retry in 0..3) {
                    val positions = layout ?: AcousticRanging.layout(names, takes)
                    if (positions != null) {
                        val times = takes.drop(first).mapNotNull { AcousticRanging.emissions(positions, it) }
                        if (times.size > RUNS / 2) {
                            layout = positions
                            return times
                        }
                    }
                    if (retry < 3) capture(retry = true)
                }
                error("Insufficient consistent acoustic measurements")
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
        val summary = CalibrationSignal(id, id, RESULT, slots = adjustments - id, before = before, after = after,
            phase = READY, attempt = ++attempt, advanced = advanced, layout = layout)
        val round = prepare(summary)
        committing = true
        val commit = summary.copy(phase = COMMIT)
        withTimeoutOrNull(60_000) {
            while (!round.complete) {
                control(commit)
                delay(100)
            }
        }
        if (round.complete) progress = RESULT
        repeat(12) {
            control(summary.copy(phase = CLOSED))
            delay(100)
        }
        finish(summary, adjustments.getValue(id), round.complete)
    }

    private suspend fun prepare(plan: CalibrationSignal): CalibrationBarrier {
        val since = elapsedRealtime()
        val round = CalibrationBarrier(plan)
        barrier = round
        // READY also publishes the previous round's receipt. Its PLAYED replies
        // are already unanimous. A missing READY reply must block the next tone,
        // not roll the host's display behind guests who received that receipt.
        while (!round.allReady) {
            checkWait(since)
            val radio = links.value
            control(plan)
            delay(100)
            if (radio != null && radio === links.value) progress = plan.step - 1
        }
        progress = plan.step - 1
        reconnecting = false
        return round
    }

    private suspend fun follow() {
        val follower = checkNotNull(guest)
        var previous: LogoSync? = null
        var lastDeadline = 0
        var since = elapsedRealtime()
        var sent = 0L
        while (true) {
            val plan = checkNotNull(follower.plan)
            val now = elapsedRealtime()
            if (attempt != plan.attempt) {
                step = plan.step
                progress = step - 1
                attempt = plan.attempt
                since = now
                sent = 0L
                if (step == RESULT) volume.close()
            }
            if (follower.phase == COMMIT && !committing) {
                committing = true
                progress = RESULT
                since = now
                sent = 0L
            }
            if (committing && (follower.closed || now - since >= 65_000)) {
                finish(plan, plan.slots.getValue(id), follower.closed)
                return
            }
            checkWait(since, 75_000)
            val tone = follower.takeTone(now)
            if (tone != null) {
                reconnecting = false
                val (packet, scanned) = tone
                val clock = LogoSync.follow(packet.signal(), scanned, id)
                previous?.let { clock.continueFrom(it, packet.age.toLong() - lastDeadline) }
                val observed = coroutineScope {
                    val mic = if (advanced) async(Dispatchers.IO) { listen(clock.start, members.size + 1, true) } else null
                    sound(clock, plan.slots.getValue(id), emptyMap(), plan.gains.getValue(id))
                    mic?.await()
                }
                previous = clock
                lastDeadline = packet.age
                follower.played(observed.usableOffsets())
                since = elapsedRealtime()
                sent = 0L
                continue
            }
            if (now - sent >= 100) {
                control(checkNotNull(follower.response()))
                sent = now
            }
            delay(20)
        }
    }

    private fun finish(packet: CalibrationSignal, correction: Int, complete: Boolean) {
        val measurement = CalibrationReport(packet.before, packet.after, complete, packet.layout, members.indexOf(id) + 1)
        app.prefs.saveCalibration(measurement, correction)
        result = measurement
    }
}

private fun SpeakerTest.Capture?.usableOffsets(): List<Int> {
    if (this == null) {
        linkTrace { "calibration microphone missing sweep" }
        return emptyList()
    }
    if (levels.any { it.clipped }) {
        linkTrace { "calibration microphone clipped slot=${levels.indexOfFirst { it.clipped }}" }
        return emptyList()
    }
    return offsets
}

@SuppressLint("MissingPermission")
private suspend fun listen(start: Long, count: Int, ranging: Boolean): SpeakerTest.Capture? {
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
        return SpeakerTest.capture(buffer, count, ranging)
    } finally {
        mic.release()
        buffer.fill(0)
    }
}
