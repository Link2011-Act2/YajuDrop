package jp.linkserver.yajudrop.transfer.quickshare

import jp.linkserver.yajudrop.session.LogoFollower
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class NearbyExtraTest {
    private val id = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16))
    @Test fun namesAndFinalAnglesSurviveSequenceWrap() {
        for (name in listOf("Nothing Phone (4a)", "機".repeat(32), "🌏".repeat(16))) {
            val hint = NearbyExtra(id, name, 32768, -90f, true)
            assertEquals(hint.copy(sequence = 0, angle = 270f), NearbyExtra.decode(hint.encode()))
            val idle = NearbyExtra(id, name, 2, null)
            assertEquals(idle, NearbyExtra.decode(idle.encode()))
        }
    }

    private fun sample(angle: Float, scanned: Long, seq: Int = 5, tick: Int = 0, released: Boolean = true) =
        NearbyHint(NearbyExtra(id, "Phone", seq, angle, released, tick), scanned)

    @Test fun releaseUsesLocalScanTimeAcrossClockSkewAndMissedPackets() {
        // Finger up at 354 degrees. Lose the initial sample and most of the refreshes.
        for (tick in listOf(0, 23950, 11000)) {
            val motion = LogoFollower(10f, 1000)
            var best: NearbyHint? = null
            for ((elapsed, latency) in listOf(240 to 160, 600 to 12, 1080 to 90, 1560 to 70)) {
                val scanned = 1000L + elapsed + latency
                val now = scanned + 65
                val next = sample((354f + elapsed * .015f).mod(360f), scanned, tick = (tick + elapsed).mod(24000))
                if (best == null || next.replaces(best)) {
                    best = next
                    motion.update(next.packet.angle!!, true, now, next.age(now)!!)
                }
            }
            assertEquals(1612L, best!!.scanned)
            assertEquals(30f, motion.advance(3400).mod(360f), .2f)
        }
    }

    @Test fun lateRepeatsDoNotUndoANewDragOrRewindAcrossZero() {
        val first = sample(359f, 200, seq = 32767)
        val better = sample(2f, 310, seq = 32767)
        val drag = sample(57f, 340, seq = 0, released = false)
        assertTrue(better.replaces(first))
        assertFalse(first.replaces(better))
        assertFalse(better.replaces(better))
        assertFalse(sample(2f, 500, seq = 32767).replaces(better))
        assertTrue(drag.replaces(better))
        assertFalse(better.replaces(drag))
        assertNull(first.age(199))
        assertNull(first.age(2401))
    }

    @Test fun malformedDataCannotBecomeAnAngleOrName() {
        assertNull(NearbyExtra.decode(ByteArray(20)))
        assertNull(NearbyExtra.decode(ByteArray(119)))
        val bytes = NearbyExtra(id, "ABC", 2, 10f).encode()
        assertNull(NearbyExtra.decode(bytes.clone().apply { this[18] = -2 }))
        assertNull(NearbyExtra.decode(bytes.clone().apply { this[22] = -1 }))
    }
}
