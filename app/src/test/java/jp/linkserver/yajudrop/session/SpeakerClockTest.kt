package jp.linkserver.yajudrop.session

import org.junit.Assert.*
import org.junit.Test

class SpeakerClockTest {
    @Test fun predictsTheSameOutputTimeWithDifferentSpeakerDelays() {
        val now = 1_234_567_800_000_000L
        val deadline = now + 100_000_000L
        fun startFrame(latencyMs: Long): Long {
            val clock = SpeakerClock()
            repeat(5) {
                clock.sample(48_000L + it * 480, now + (latencyMs + it * 10) * 1_000_000)
            }
            return clock.frameAt(deadline)!!
        }
        assertEquals(48_000L + 80 * 48, startFrame(20))
        assertEquals(48_000L + 20 * 48, startFrame(80))
        assertEquals(48_000L - 10 * 48, startFrame(110))
    }

    @Test fun ignoresStaleSamplesAndAnIsolatedTimestampJump() {
        val clock = SpeakerClock()
        repeat(10) { clock.sample(480, 10_000_000L) }
        clock.sample(960, 20_000_000L)
        assertNull(clock.frameAt(100_000_000L))
        clock.sample(1440, 55_000_000L)
        clock.sample(1920, 40_000_000L)
        clock.sample(2400, 50_000_000L)
        assertEquals(4800L, clock.frameAt(100_000_000L))
        assertEquals(4848L, clock.frameAt(101_000_000L))
    }

    @Test fun correctionIsSmallAndOpposesMeasuredDrift() {
        assertEquals(48_000, SpeakerClock.rate(96))
        assertEquals(47_880, SpeakerClock.rate(240))
        assertEquals(48_120, SpeakerClock.rate(-240))
        assertEquals(47_760, SpeakerClock.rate(4800))
    }
}
