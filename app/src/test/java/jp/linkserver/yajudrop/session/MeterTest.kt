package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.TransferNotice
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

    @Test fun backgroundRetainsBothCandidatesUntilTheOffer() {
        val pending = frame.copy(action = Action.SEND, phase = Phase.PREPARE, route = Route.LAN, comparingRoutes = true)
        for (route in listOf(Route.LAN, Route.NEARBY)) {
            val probing = pending.copy(phase = Phase.CONNECT, route = route)
            for (candidate in Route.entries) {
                val compared = candidate == Route.LAN || candidate == Route.NEARBY
                assertEquals(compared, pending.needsTransport(candidate))
                assertEquals(compared, probing.needsTransport(candidate))
                assertEquals(candidate == route, probing.copy(comparingRoutes = false).needsTransport(candidate))
                assertFalse(probing.copy(phase = Phase.FAILED).needsTransport(candidate))
            }
        }
        assertTrue(frame.needsTransport(Route.QUICK_SHARE))
        assertFalse(frame.needsTransport(Route.LAN))
    }

    @Test fun onlyUncopiedMessagesDeferTheNextPrompt() {
        val result = frame.copy(phase = Phase.DONE, messageText = "hello")
        assertTrue(result.awaitingCopy)
        assertFalse(result.copy(messageCopied = true).awaitingCopy)
        assertFalse(result.copy(messageText = null).awaitingCopy)
        assertFalse(result.copy(phase = Phase.FAILED).awaitingCopy)
    }

    @Test fun senderPinIsLimitedToApprovalAndNeverShownInNotification() {
        state.value = frame.copy(action = Action.SEND)
        meter.phase(Phase.APPROVAL) { it.copy(pairingCode = "0321") }
        assertEquals("0321", frame.pairingCode)
        assertTrue(frame.canCancel)
        assertFalse(TransferNotice(frame).toString().contains("0321"))
        meter.phase(Phase.ENCODE)
        assertNull(frame.pairingCode)
    }

    @Test fun notificationShowsWhoseTurnItIsWithoutIncludingTheCode() {
        val connecting = frame.copy(action = Action.SEND, phase = Phase.CONNECT)
        assertEquals(R.string.connecting, TransferNotice(connecting).titleRes)
        assertEquals(R.string.compare_pin, TransferNotice(connecting, comparing = true).titleRes)
        val waiting = connecting.copy(phase = Phase.APPROVAL)
        assertEquals(R.string.awaiting_approval, TransferNotice(waiting).titleRes)
        assertEquals(R.string.pin_required, TransferNotice(waiting, enteringPin = true).titleRes)
        assertEquals(R.string.receiving, TransferNotice(frame, comparing = true).titleRes)
    }

    @Test fun progressDetailIdentifiesOnlyTheTransportAndRealPercentage() {
        val item = frame.copy(title = "private.pdf", peer = "personal phone", total = 1000, bytes = 798)
        assertEquals(Route.QUICK_SHARE, TransferNotice(item).transport)
        assertEquals(79, TransferNotice(item).percent)
        assertEquals(99, TransferNotice(item.copy(bytes = 1000)).percent)
        val complete = TransferNotice(item.copy(route = Route.LAN, finished = true))
        assertEquals(Route.LAN, complete.transport)
        assertEquals(100, complete.percent)
        assertNull(TransferNotice(item.copy(phase = Phase.VERIFY)).transport)
        assertNull(TransferNotice(frame.copy(phase = Phase.CONNECT), comparing = true).transport)
        assertEquals(Route.QUICK_SHARE, TransferNotice(frame).transport)
    }

    @Test fun noticesChangeOnlyWhenTheVisibleStatusChanges() {
        val waiting = TransferNotice(frame)
        assertTrue(waiting.indeterminate)
        val first = frame.copy(total = 10_000, bytes = 20)
        val notice = TransferNotice(first)
        assertNotEquals(waiting, notice)
        assertEquals(notice, TransferNotice(first.copy(bytes = 99, speed = 32, title = "private.txt")))
        assertNotEquals(notice, TransferNotice(first.copy(bytes = 100)))
        assertNotEquals(notice, TransferNotice(first.copy(phase = Phase.VERIFY)))
        val save = first.copy(phase = Phase.SAVE)
        assertNotEquals(TransferNotice(save), TransferNotice(save.copy(phase = Phase.COMMIT)))
        assertFalse(TransferNotice(frame.copy(finished = true)).indeterminate)
    }

    @Test fun firstBytesAndAlreadySampledRadioUpdatesAreNotDropped() {
        meter.progress(0, 100_000)
        now += 2
        meter.progress(500, 100_000)
        assertEquals(500, frame.bytes)
        assertEquals(0, frame.percent)
        now += 4 // Two Binder callbacks can be dispatched close together after a pause.
        meter.progress(1500, 100_000)
        assertEquals(1500, frame.bytes)
        assertEquals(1, frame.percent)
        meter.phase(Phase.TRANSFER) { it.copy(route = Route.LAN) }
        meter.progress(0, 100_000)
        now++
        meter.progress(1, 100_000)
        assertEquals(1, frame.bytes)
        meter.progress(100, 100_000)
        assertEquals(1, frame.bytes)
        now += 70
        meter.progress(1500, 100_000)
        assertEquals(1500, frame.bytes)
    }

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
        assertEquals(Phase.READ, frame.phase)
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

    @Test fun verificationDoesNotReuseTheCopyCounterOrItsNotification() {
        meter.verifying(990, 1_000, motion = false)
        assertEquals(99, frame.percent)
        val reading = TransferNotice(frame)
        meter.phase(Phase.VERIFY)
        meter.progress(16, 800)
        meter.verifying(1_000, 1_000, motion = false)
        assertEquals(2, frame.percent)
        assertEquals(800, frame.total)
        assertNotEquals(reading.titleRes, TransferNotice(frame).titleRes)
    }

    @Test fun verifyingIgnoresOtherOperationsAndHonorsReducedMotion() {
        meter.progress(100, 100)
        meter.verifying(1, 100, motion = false)
        assertEquals(Phase.READ, frame.phase)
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

    @Test fun aFastFirstPacketDoesNotIncludeSecondsOfConnectionSetupInItsSpeed() {
        val total = 3L shl 20
        // Android can upgrade either before the first FILE bytes or with the first update.
        for (alreadyFast in listOf(false, true)) {
            meter.phase(Phase.TRANSFER)
            meter.progress(0, total, highBandwidth = alreadyFast)
            now += 4_700
            meter.progress(65_536, total, highBandwidth = true)
            assertEquals(65_536L, frame.bytes)
            assertEquals(2, frame.percent)
            assertEquals(0L, frame.speed)
            assertNull(frame.remainingSeconds)
            now += 100
            meter.progress(393_216, total, highBandwidth = true)
            assertEquals(12, frame.percent)
            assertNull(frame.remainingSeconds)
            now += 400
            meter.progress(1_114_112, total, highBandwidth = true)
            assertEquals(2L shl 20, frame.speed)
            assertNull(frame.remainingSeconds)
        }
    }

    @Test fun bandwidthUpgradeStartsANewSpeedSampleWithoutChangingProgress() {
        val total = 64L shl 20
        now += 40_000
        meter.progress(4L shl 20, total, highBandwidth = false)
        assertTrue(frame.speed > 0)
        assertNull(frame.remainingSeconds)
        now += 1
        meter.progress(4L shl 20, total, highBandwidth = true)
        assertEquals(6, frame.percent)
        assertEquals(0L, frame.speed)
        assertNull(frame.remainingSeconds)
        now += 500
        meter.progress(6L shl 20, total, highBandwidth = true)
        assertEquals(4L shl 20, frame.speed)
        assertEquals(15L, frame.remainingSeconds)
        meter.phase(Phase.VERIFY)
        assertNull(frame.highBandwidth)
    }

    @Test fun lowBandwidthUsesMeasuredRateAfterNegotiationWindow() {
        val total = 64L shl 20
        now += 59_000
        meter.progress(5_900_000, total, highBandwidth = false)
        assertNull(frame.remainingSeconds)
        now += 1_000
        meter.progress(6_000_000, total)
        assertEquals(100_000, frame.speed)
        assertEquals(612L, frame.remainingSeconds)
    }

    @Test fun sustainedBluetoothAndLocalWifiShowUsefulEstimates() {
        now += 30_000
        meter.progress(120_000, 1_200_000)
        assertEquals(270L, frame.remainingSeconds)
        assertEquals(270L, frame.copy(route = Route.QUICK_SHARE).remainingSeconds)
        assertEquals(270L, frame.copy(route = Route.LAN, started = now - 2_000).remainingSeconds)
        assertNull(frame.copy(started = now - 800).remainingSeconds)
        assertNull(frame.copy(total = 140_000).remainingSeconds)
        assertNull(frame.copy(total = 0).remainingSeconds)
    }
}
