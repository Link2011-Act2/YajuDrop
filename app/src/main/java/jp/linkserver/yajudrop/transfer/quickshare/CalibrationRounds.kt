package jp.linkserver.yajudrop.transfer.quickshare

import jp.linkserver.yajudrop.transfer.quickshare.CalibrationPhase.*
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationSignal.Companion.BASELINE
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationSignal.Companion.RESULT

/** Advance the local countdown/probe to the instant a socket poll is answered. */
internal fun CalibrationSignal.atSendTime(elapsed: Long): CalibrationSignal? {
    if (phase != TONE) return this
    if (elapsed !in 0..200) return null
    val ms = if (sender == host) millis - elapsed else millis + elapsed
    return if (ms in 0..LogoSignal.LEAD) copy(millis = ms.toInt()) else null
}

/** One immutable roster. A retry has its own number even if it repeats the same sound. */
internal class CalibrationBarrier(private val plan: CalibrationSignal) {
    private val ready = mutableSetOf<Int>()
    private val played = mutableMapOf<Int, List<Int>>()
    fun observations() = plan.slots.keys.map { played.getValue(it) }
    var missed = false
        private set
    val allReady get() = ready.size == plan.slots.size
    val complete get() = played.size == plan.slots.size

    fun receive(packet: CalibrationSignal) {
        if (packet.advanced != plan.advanced || packet.host != plan.host || packet.sender !in plan.slots ||
            packet.step != plan.step || packet.attempt != plan.attempt) return
        when {
            packet.phase == READY -> ready += packet.sender
            !allReady -> return
            packet.phase == MISSED && plan.step < RESULT -> missed = true
            packet.phase == PLAYED && plan.step < RESULT -> {
                if (packet.offsets.isNotEmpty() && packet.offsets.size != plan.slots.size + 1) return
                played.putIfAbsent(packet.sender, packet.offsets)
            }
            packet.phase == COMMIT && plan.step == RESULT -> played[packet.sender] = emptyList()
        }
    }
}

/** Accept only the next host-approved step. Old packets from either transport can arrive late. */
internal class CalibrationGuest(private val self: Int, private val host: Int, private val members: List<Int>) {
    var plan: CalibrationSignal? = null
        private set
    var phase = READY
        private set
    var closed = false
        private set
    private var playing = false
    private var offsets = emptyList<Int>()
    private var pending: Pair<CalibrationSignal, Long>? = null
    val step get() = plan?.step ?: 0

    fun response(): CalibrationSignal? {
        val p = plan ?: return null
        return CalibrationSignal(self, host, p.step, phase = phase, attempt = p.attempt,
            advanced = p.advanced, offsets = offsets)
    }

    fun receive(p: CalibrationSignal, scanned: Long) {
        if (p.sender != host || p.host != host || p.slots.keys.toList() != members || self !in p.slots ||
            p.step !in 1..RESULT || p.attempt <= 0) return
        val old = plan
        if (old != null && p.advanced != old.advanced) return
        if (p.phase == READY) {
            if (p.attempt <= (old?.attempt ?: 0)) return
            val next = p.step == step + 1 && (old == null || phase == PLAYED)
            val retry = p.step == step && step < RESULT && !playing
            if (!next && !retry) return
            if (p.step < RESULT && self !in p.gains) return
            if (p.step <= BASELINE && p.slots[self] != 0) return
            if (step > BASELINE && p.slots[self] != old?.slots?.get(self)) return
            plan = p
            offsets = emptyList()
            phase = READY
            pending = null
            return
        }
        if (old == null || p.step != step || p.attempt != old.attempt || p.slots != old.slots ||
            p.gains != old.gains || p.before != old.before || p.after != old.after || p.layout != old.layout) return
        if (step == RESULT) {
            if (p.phase == COMMIT) phase = COMMIT
            if (p.phase == CLOSED && phase == COMMIT) closed = true
        } else if (phase == READY && !playing) {
            when (p.phase) {
                TONE -> if (pending == null || scanned > pending!!.second) pending = p to scanned
                POLL -> { pending = null; phase = MISSED }
                else -> Unit
            }
        }
    }

    fun takeTone(now: Long): Pair<CalibrationSignal, Long>? {
        val tone = pending ?: return null
        pending = null
        // Leave enough time to route and prime the AudioTrack. Never count an expired cue.
        if (tone.first.millis - (now - tone.second) < 350) {
            phase = MISSED
            return null
        }
        playing = true
        return tone
    }

    fun played(observed: List<Int> = emptyList()) {
        check(playing)
        offsets = observed
        playing = false
        phase = PLAYED
    }
}
