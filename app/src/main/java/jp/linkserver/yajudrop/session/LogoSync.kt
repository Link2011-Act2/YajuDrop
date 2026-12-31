package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.transfer.quickshare.LogoSignal
import kotlin.random.Random

internal class LogoTaps {
    private var last = 0L
    private var count = 0

    fun tap(now: Long): Int {
        count = if (count < TARGET && now - last in 0..GAP) count + 1 else 1
        last = now
        return count
    }

    companion object {
        const val TARGET = 19
        const val GAP = 200L
    }
}

/** All times are local elapsedRealtime milliseconds, including the BLE scan timestamps. */
internal class LogoSync private constructor(
    val token: Int,
    private val origin: Long,
    private val probe: Int,
    @Volatile private var upper: Long,
) {
    @Volatile private var lower: Long? = null
    private val replies = mutableMapOf<Int, Int>()
    val leader get() = probe == 0
    val roundTrip get() = lower?.let { upper - it }
    // An odd round trip puts the midpoint half a millisecond between ticks.
    // Preserve that fraction until the speaker deadline is converted to frames.
    val startNanos get() = lower?.let { (it + upper) * 500_000L } ?: upper * 1_000_000L
    val start get() = startNanos / 1_000_000L

    // Calibration tones share a host clock. Shift both limits by the actual
    // interval between deadlines, so a slow BLE exchange needn't reset the clock.
    private var carriedMs = 0L
    fun continueFrom(previous: LogoSync, intervalMs: Long) {
        if (leader || previous.probe != probe || intervalMs !in 1..12_000) return
        val earliest = previous.lower ?: return
        // Allow 1 ms of clock drift for every 10 s of reused observations.
        val age = previous.carriedMs + intervalMs
        val slack = age / 10_000
        val low = earliest + intervalMs - slack
        val high = minOf(upper, previous.upper + intervalMs + slack)
        if (low !in origin..high) return
        lower = low
        upper = high
        carriedMs = age % 10_000
    }

    fun signal(now: Long): LogoSignal? {
        if (now >= start) return null
        return if (probe == 0) LogoSignal(token, (start - now).toInt(), replies = replies.toMap())
        else LogoSignal(token, (now - origin).toInt(), probe)
    }

    fun receive(signal: LogoSignal, scanned: Long) {
        if (signal.token != token || scanned !in origin until start) return
        if (probe == 0 && signal.probe != 0) {
            // The return trip subtracts its latency from the follower's initial countdown.
            val remaining = (start - scanned).toInt() + signal.millis
            if (remaining > LogoSignal.LEAD) return
            if (replies.size < LogoSignal.MAX_REPLIES || signal.probe in replies) {
                replies[signal.probe] = maxOf(replies[signal.probe] ?: 0, remaining)
            }
        } else if (probe != 0 && signal.probe == 0) {
            // Forward samples arrive late, replies early. Keep the tightest bounds,
            // then split the residual round trip without comparing device clocks.
            val next = minOf(upper, scanned + signal.millis)
            if (next < (lower ?: origin)) return
            upper = next
            signal.replies[probe]?.let { time ->
                if (origin + time <= upper) lower = maxOf(lower ?: origin, origin + time)
            }
        }
    }

    companion object {
        fun lead(now: Long) = LogoSync(Random.nextInt(), now, 0, now + LogoSignal.LEAD)
        fun follow(signal: LogoSignal, scanned: Long, probe: Int = Random.nextInt(1, Int.MAX_VALUE)) =
            LogoSync(signal.token, scanned, probe, scanned + signal.millis)
    }
}
