package jp.linkserver.yajudrop.transfer

import jp.linkserver.yajudrop.transfer.quickshare.DirectCapability
import kotlin.math.pow

internal const val MIB = 1024 * 1024
internal const val DIRECT_MIN = 256 * 1024

// Coarse sender-side buckets only. No address, discovery token or network name.
// The current AP band is a concurrency hint, never a restriction on P2P.
internal data class RadioProfile(val stationBand: Int, val fiveCandidate: Boolean, val remote: DirectCapability) {
    val prior: Double get() = when {
        remote == DirectCapability.FIVE && fiveCandidate -> .95
        stationBand == 5 && fiveCandidate -> .90
        fiveCandidate -> .80
        else -> .68
    }

    // A usable non-DFS channel on an already active 5 GHz radio is stronger
    // evidence than band support alone. Keep uncertain environments conservative.
    val initialFiveRate get() = if (stationBand == 5 && fiveCandidate) 30.0 else 15.0
    val initialSetup get() = if (stationBand == 5 && fiveCandidate) 2.25 else 3.0
}

internal data class DirectEstimate(
    val fiveChance: Double = .68,
    val fiveRate: Double = 15.0,
    val twoRate: Double = 4.0,
    val setup: Double = 3.0,
    val risk: Double = 0.0,
    val samples: Int = 0,
) {
    // Mix seconds, not speeds. A slow fallback costs more than a fast success saves.
    val rate get() = 1.0 / (fiveChance / fiveRate + (1 - fiveChance) / twoRate)
    fun seconds(bytes: Long, overlap: Double = 0.0) =
        (setup - overlap).coerceAtLeast(0.0) + risk + bytes.toDouble() / MIB / rate
}

internal class DirectHistory(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private data class Point(val profile: RadioProfile, val time: Long, val band: Int, val setup: Double, val rate: Double?)
    private val points = ArrayDeque<Point>()

    private fun prune(now: Long) {
        points.removeAll { now - it.time !in 0 until 86_400_000L }
    }

    // Only called on acknowledged sends or explicit exhaustion of all group
    // attempts (band 0). Cancellation, refusal and application errors never enter.
    @Synchronized
    fun record(profile: RadioProfile, band: Int, setupMs: Long, bytes: Long, dataMs: Long) {
        if ((band != 0 && band != 2 && band != 5 && band != 6) || setupMs !in 1..120_000) return
        val now = clock()
        prune(now)
        val rate = if (band != 0 && bytes >= 8L * MIB && dataMs >= 100)
            bytes.toDouble() / MIB * 1000 / dataMs else null
        if (points.size >= 48) points.removeFirst()
        points.addLast(Point(profile, now, band, (setupMs / 1000.0).coerceIn(.3, 20.0), rate))
    }

    @Synchronized
    fun predict(profile: RadioProfile): DirectEstimate {
        val now = clock()
        prune(now)
        var p = profile.prior
        var five = profile.initialFiveRate
        var two = 4.0
        var setup = profile.initialSetup
        var risk = 0.0
        var count = 0
        for (point in points) {
            if (point.profile != profile) continue
            count++
            val weight = .32 * .5.pow((now - point.time) / 21_600_000.0)
            fun update(old: Double, value: Double) = old + weight * (value - old)
            p = update(p, if (point.band >= 5) 1.0 else 0.0)
            risk = update(risk, if (point.band == 0) 12.0 else 0.0)
            if (point.band == 0) {
                five = update(five, profile.initialFiveRate)
                two = update(two, 4.0)
                continue
            }
            setup = update(setup, point.setup)
            val rate = point.rate ?: continue
            // Limit the influence of a single burst, pause or buffered write.
            fun smooth(old: Double) = update(old, rate.coerceIn(old / 3, old * 3)).coerceIn(.25, 160.0)
            if (point.band >= 5) five = smooth(five) else two = smooth(two)
        }
        return DirectEstimate(p, five, two, setup, risk, count)
    }

    companion object {
        val sending = DirectHistory()
    }
}
