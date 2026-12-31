package jp.linkserver.yajudrop.session

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Map the common movie deadline into the output frame counter of a 48 kHz track. */
internal class SpeakerClock {
    private val offsets = ArrayDeque<Long>()
    private var previous = -1L

    fun sample(frame: Long, timestampNs: Long) {
        if (frame <= previous || frame <= 0) return
        previous = frame
        if (offsets.size == 5) offsets.removeFirst()
        offsets.addLast(frame - frames(timestampNs))
    }

    fun frameAt(deadlineNs: Long): Long? {
        if (offsets.size < 3) return null
        val sorted = offsets.sorted()
        return sorted[sorted.size / 2] + frames(deadlineNs)
    }

    companion object {
        const val RATE = 48_000
        fun frames(ns: Long) = (ns * (RATE / 1_000_000_000.0)).roundToLong()

        // An observed frame ahead of the common timeline needs a slightly slower clock.
        fun rate(errorFrames: Long): Int {
            if (abs(errorFrames) <= RATE * 2 / 1000) return RATE
            return RATE - (errorFrames / 2.0).roundToInt().coerceIn(-240, 240)
        }
    }
}
