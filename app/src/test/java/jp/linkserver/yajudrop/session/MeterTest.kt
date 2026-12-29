package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.transfer.Route
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class MeterTest {
    private var now = 50_000L
    private val state = MutableStateFlow<Frame?>(Frame(Action.RECEIVE, Phase.TRANSFER, "",
        started = now, route = Route.QUICK_SHARE))
    private val meter = Meter(state) { now }
    private val frame get() = checkNotNull(state.value)

    @Test fun percentagesUseIntegerBytesAndRequireConfirmation() {
        for (n in 0L..100) {
            now += 100L
            meter.progress(n, 100)
            assertEquals(minOf(99, n.toInt()), frame.percent)
        }
        meter.finish()
        assertEquals(100, frame.percent)
        meter.phase(Phase.VERIFY)
        assertEquals(0, frame.percent)
        assertEquals(0L, frame.speed)
        assertNull(frame.remainingSeconds)
        meter.progress(1L shl 39, 1L shl 40)
        assertEquals(50, frame.percent)
    }

    @Test fun fileSuccessLandsBeforePrivateCopyUsesItsOwnCounters() {
        val size = 2L shl 30
        now += 1_000
        meter.progress(size, size)
        assertEquals(99, frame.percent)
        meter.verifying(0, size, motion = true)
        assertEquals(Phase.TRANSFER, frame.phase)
        assertEquals(100, frame.percent)
        now += LANDING_MS - 1
        meter.verifying(size / 8, size, motion = true)
        assertTrue(frame.finished)
        assertEquals(size, frame.bytes)
        now++
        meter.verifying(size / 4, size, motion = true)
        assertEquals(Phase.VERIFY, frame.phase)
        assertEquals(25, frame.percent)
        assertEquals(0, frame.speed)
        assertFalse(frame.finished)
        now += 400
        meter.verifying(size / 2, size, motion = true)
        assertEquals(50, frame.percent)
        meter.phase(Phase.CANCELLED)
        meter.verifying(size, size, motion = true)
        assertEquals(Phase.CANCELLED, frame.phase)
    }

    @Test fun verifyingIgnoresOtherOperationsAndHonorsReducedMotion() {
        meter.progress(100, 100)
        meter.verifying(1, 100, motion = false)
        assertEquals(Phase.VERIFY, frame.phase)
        assertEquals(1, frame.percent)
        meter.phase(Phase.ENCODE)
        meter.verifying(70, 100, motion = false)
        assertEquals(0, frame.percent)
        meter.phase(Phase.TRANSFER) { it.copy(action = Action.SEND) }
        meter.verifying(80, 100, motion = false)
        assertEquals(Phase.TRANSFER, frame.phase)
        assertFalse(frame.finished)
    }

    @Test fun slowBootstrapDoesNotPredictTheWholeTransfer() {
        val total = 64L shl 20
        now += 10_000
        meter.progress(40_000, total)
        assertEquals(4_000, frame.speed)
        assertNull(frame.remainingSeconds)
        now += 1_000
        meter.progress(40_000 + (4L shl 20), total)
        assertEquals(4L shl 20, frame.speed)
        assertEquals(15L, frame.remainingSeconds)
        val sample = frame.measuredAt
        now += 9_000
        meter.progress(frame.bytes, total)
        assertEquals(sample, frame.measuredAt)
        assertEquals(6, frame.percent)
    }

    @Test fun sustainedBluetoothAndLocalWifiShowUsefulEstimates() {
        now += 30_000
        meter.progress(120_000, 1_200_000)
        assertEquals(270L, frame.remainingSeconds)
        assertEquals(270L, frame.copy(route = Route.NEARBY).remainingSeconds)
        assertEquals(270L, frame.copy(route = Route.LAN, started = now - 2_000).remainingSeconds)
        assertNull(frame.copy(started = now - 800).remainingSeconds)
        assertNull(frame.copy(total = 140_000).remainingSeconds)
        assertNull(frame.copy(total = 0).remainingSeconds)
    }
}
