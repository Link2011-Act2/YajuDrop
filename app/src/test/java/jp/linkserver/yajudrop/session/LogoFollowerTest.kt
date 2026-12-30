package jp.linkserver.yajudrop.session

import org.junit.Assert.*
import org.junit.Test

class LogoFollowerTest {
    @Test fun sparseSamplesKeepMovingAndDontResetVelocity() {
        val motion = LogoFollower(0f, 0)
        motion.update(45f, false, 0, 0)
        val early = motion.advance(75)
        assertTrue(early in 1f..40f)
        val before = motion.advance(150)
        val at = motion.advance(160)
        assertTrue(before > early)
        motion.update(90f, false, 160, 0)
        assertEquals(at, motion.advance(160), 0.001f)
        assertTrue(motion.advance(170) - at >= at - before)
        assertTrue(motion.advance(410) > 80f)
    }

    @Test fun crossesZeroAndReversesWithoutJumping() {
        val motion = LogoFollower(350f, 0)
        motion.update(10f, false, 0, 0)
        assertTrue(motion.advance(150) in 360f..370f)
        motion.update(340f, false, 150, 0)
        assertEquals(340f, motion.advance(800), 0.1f)
        assertFalse(motion.finished(800))
        assertTrue(motion.finished(1450))
    }

    @Test fun skippedFramesAndDelayedReleaseKeepTheSamePhase() {
        fun run(step: Long): Float {
            val motion = LogoFollower(20f, 0)
            motion.update(110f, false, 0, 0)
            for (time in 1L until 210L step step) motion.advance(time)
            motion.update(175f, true, 210, 100)
            for (time in 211L until 450L step step) motion.advance(time)
            val middle = motion.advance(450)
            assertFalse(motion.finished(450))
            assertEquals(184f, motion.advance(710), 0.01f)
            assertTrue(motion.finished(710))
            return middle
        }
        assertEquals(run(8), run(200), 0.01f)
    }
}
