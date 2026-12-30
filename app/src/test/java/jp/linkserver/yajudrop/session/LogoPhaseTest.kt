package jp.linkserver.yajudrop.session

import org.junit.Assert.*
import org.junit.Test

class LogoPhaseTest {
    @Test fun threeIndependentClocksConvergeAndKeepPhase() {
        val now = 999_999L
        val devices = listOf(0L, 6000L, 16000L).mapIndexed { i, offset ->
            val uptime = 42_000L + 700_000 * i
            val local = LogoPhase(uptime - offset)
            val synced = local.align(uptime, now)
            assertEquals(local.degrees(uptime), synced.degrees(uptime), 0.0001f)
            assertSame(synced, synced.align(uptime + 3000, now + 8888))
            uptime to synced
        }
        for (delay in listOf(1800L, 24_000L, 3_600_000L)) {
            for ((uptime, synced) in devices) {
                assertEquals(LogoPhase(0).degrees(now + delay), synced.degrees(uptime + delay), 0.001f)
            }
        }
    }

    @Test fun wrapAroundTakesShortPath() {
        val phase = LogoPhase(0).align(23_900, 100)
        assertEquals(358.5f, phase.degrees(23_900), 0.001f)
        assertEquals(13.5f, phase.degrees(24_800), 0.001f)
        assertEquals(28.5f, phase.degrees(25_700), 0.001f)
        assertEquals(28.5f, phase.degrees(49_700), 0.001f)
    }
}
