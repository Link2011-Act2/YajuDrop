package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.quickshare.DirectCapability
import kotlinx.coroutines.*
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException

@OptIn(ExperimentalCoroutinesApi::class)
class RoutePredictionTest {
    private var now = 0L
    private val history = DirectHistory { now }
    private val key = RadioProfile(2, true, DirectCapability.CHANNELS)
    private val peer = Peer(Route.NEARBY, "tablet", "ble", direct = true)
    private val sizes = listOf(65536L, 262144L) + listOf(1, 10, 32, 100, 256, 1024, 4096, 8192).map { it.toLong() * MIB }
    private val speeds = listOf(.1, .5, 1.0, 2.0, 4.0, 8.0, 15.0, 30.0, 60.0, 100.0, 200.0)

    @Test fun timeAndBreakEvenAcrossSizesAndBands() {
        val estimates = listOf(DirectEstimate(), DirectEstimate(.95), DirectEstimate(.1),
            DirectEstimate(0.0), DirectEstimate(1.0, 80.0), DirectEstimate(.9, 2.0))
        for (estimate in estimates) for (bytes in sizes) {
            var lanWon = false
            for (speed in speeds) {
                val direct = preferDirect(bytes, speed, estimate, true)
                if (direct) {
                    assertFalse(lanWon)
                    assertTrue(bytes >= 8L * MIB)
                    assertTrue(estimate.seconds(bytes) < bytes.toDouble() / MIB / speed)
                } else lanWon = true
            }
        }
        assertFalse(preferDirect(32L * MIB, 8.0, DirectEstimate(.95), true))
        assertTrue(preferDirect(256L * MIB, 8.0, DirectEstimate(.95), true))
        assertFalse(preferDirect(256L * MIB, 8.0, DirectEstimate(0.0), true))
    }

    @Test fun simultaneousEncodingIsNotChargedTwice() {
        val estimate = history.predict(key.copy(stationBand = 5))
        assertTrue(preferDirect(32L * MIB, 8.0, estimate, true, 1.72))
        assertFalse(preferDirect(32L * MIB, 8.0, estimate, true))
        assertFalse(preferDirect(32L * MIB, 15.0, estimate, true, 1.72))
        assertTrue(shouldRefine(256L * MIB, 56.0, 63_000_000))
        assertFalse(shouldRefine(256L * MIB, 56.0, 4_000_000))
    }

    @Test fun bufferedTailOnMediumTransferNeedsIndependentEvidence() {
        val rate = LanSample(112_000_000, 250_000).coarseRate()
        assertTrue(shouldRefine(32L * MIB, rate, 112_000_000))
        assertFalse(shouldRefine(32L * MIB, rate, 8_000_000))
        assertFalse(shouldRefine(10L * MIB, rate, 112_000_000))
    }

    @Test fun expectationIncludesSlowFallback() {
        val estimate = DirectEstimate(.5, 16.0, 4.0)
        assertEquals(13.0, estimate.seconds(64L * MIB), .001)
        assertTrue(history.predict(key).fiveChance > .5)
        assertTrue(history.predict(key.copy(fiveCandidate = false)).fiveChance < history.predict(key).fiveChance)
    }

    @Test fun smallAndCorruptObservationsCannotTrainSpeed() {
        history.record(key, 9, 2000, Long.MAX_VALUE, 1)
        history.record(key, 5, -1, Long.MAX_VALUE, 0)
        assertEquals(0, history.predict(key).samples)
        history.record(key, 5, 2000, MIB.toLong(), 500)
        history.record(key, 5, 2000, 32L * MIB, 0)
        assertEquals(15.0, history.predict(key).fiveRate, .001)
        history.record(key, 5, 2000, Long.MAX_VALUE, 101)
        assertTrue(history.predict(key).fiveRate in 15.0..26.0)
    }

    @Test fun agingExpiryAndCapacity() {
        val prior = history.predict(key)
        repeat(80) { history.record(key, 5, 1200, 64L * MIB, 1000) }
        val trained = history.predict(key)
        assertEquals(48, trained.samples)
        assertTrue(trained.setup < 1.3)
        assertTrue(trained.fiveRate > 60)
        now += 23 * 3600_000L
        assertTrue(history.predict(key).fiveRate < trained.fiveRate)
        now += 3600_000
        assertEquals(prior, history.predict(key))
    }

    @Test fun directionAndNetworkIndependentOfIdentifiers() {
        history.record(key, 2, 9000, 32L * MIB, 16000)
        val prediction = history.predict(key)
        assertEquals(15.0, prediction.fiveRate, .01)
        assertTrue(prediction.twoRate < 4.0 && prediction.fiveChance < key.prior)
        assertEquals(0, history.predict(key.copy(stationBand = 5)).samples)
        assertEquals(0, history.predict(key.copy(remote = DirectCapability.AUTO)).samples)
        assertEquals(0, DirectHistory().predict(key).samples)
    }

    @Test fun failuresAndSlowTransfersReduceOptimism() {
        repeat(5) { history.record(key, 5, 1200, 64L * MIB, 1300) }
        val good = history.predict(key)
        repeat(3) { history.record(key, 0, 6000, 0, 0) }
        val failed = history.predict(key)
        assertTrue(failed.risk > 5 && failed.fiveChance < .5 && failed.fiveRate < good.fiveRate)
        repeat(10) { history.record(key, 5, 1500, 32L * MIB, 16000) }
        assertTrue(history.predict(key).fiveRate < 6.0)
    }

    @Test fun alreadyBufferedTailIsLimitedBySenderAndRttIsExcluded() {
        assertEquals(82_031_250, LinkSample.duration(23_000_000, 140_000_000, 93_750_000, true))
        assertEquals(4_000_000, LinkSample.duration(4_000_000, 100_000_000, 120_000, false))
        assertEquals(0, LinkSample.duration(8_000_000, 1, 1, false))
    }

    @Test fun boundedAndFiniteForShortIntervalsAndHugeFiles() {
        for (nanos in listOf(-1L, 0L, 1L, Long.MAX_VALUE)) {
            assertTrue(LanSample(nanos, nanos).coarseRate() in .02..500.0)
        }
        assertTrue(DirectEstimate().seconds(Long.MAX_VALUE).isFinite())
        for (bad in listOf(0.0, Double.NaN, Double.POSITIVE_INFINITY, -1.0))
            assertFalse(preferDirect(Long.MAX_VALUE, bad, DirectEstimate(), true))
        assertFalse(shouldRefine(64L * 1024, 2.0))
        assertFalse(shouldRefine(32L * MIB, 15.0, 60_000_000))
        assertTrue(shouldRefine(32L * MIB, 8.0, 60_000_000))
        assertFalse(shouldRefine(1024L * MIB, 100.0))
        assertFalse(shouldRefine(1024L * MIB, .1))
    }

    private suspend fun choose(probe: LanSample, supported: Boolean = true, delayMs: Long = 0,
        available: Boolean = true, size: Long = 32L * MIB): Route {
        val offers = mutableListOf<Route>()
        autoSend(size, true, { probe }, { start -> start(); offers += Route.LAN }, { peer },
            { _, trial ->
                delay(delayMs)
                trial.ready.complete(supported)
                trial.selected.await()
                offers += Route.NEARBY
            }, { _, _, _ -> }, { available })
        return offers.single()
    }

    @Test fun refinedRateChangesVerdictAndOnlyOneRequestIsMade() = runTest {
        var released = 0
        val probe = LanSample(19_000_000, 1_000_000, true, { 82_031_250 }, { released++ })
        assertEquals(Route.NEARBY, choose(probe, delayMs = 500))
        assertEquals(Route.LAN, choose(probe.copy(refine = { 2_000_000 })))
        assertEquals(Route.LAN, choose(probe, delayMs = 2200))
        assertEquals(Route.LAN, choose(probe, supported = false))
        assertEquals(4, released)
    }

    @Test fun slowBurstAndRadioPreparationOverlapWithoutSendingAnOffer() = runTest {
        val slow = LanSample(80_000_000, 4_000_000, true, { delay(180); 82_031_250 })
        assertEquals(Route.NEARBY, choose(slow, delayMs = 600))
        assertEquals(600L, currentTime)
        assertEquals(Route.LAN, choose(slow.copy(refine = { delay(180); 1_000_000 }), delayMs = 600))
        assertEquals(780L, currentTime)
    }

    @Test fun marginalSavingStopsTheRadioEarlyButALargeWinCanWait() = runTest {
        // The same 1.5 s handshake would use up a small predicted saving.
        val medium = LanSample(90_000_000, 900_000, true, { 26_000_000 })
        assertEquals(Route.LAN, choose(medium, delayMs = 1500))
        assertTrue(currentTime in 1 until 1500)
        assertEquals(Route.NEARBY, choose(medium.copy(refine = { 160_000_000 }), delayMs = 1500))
    }

    @Test fun directUnavailableCannotStealPendingLargeLanSend() = runTest {
        var route: Route? = null
        autoSend(256L * MIB, true, { delay(400); LanSample(100_000_000) },
            { start -> start() }, { peer }, { _, trial ->
                trial.ready.complete(false)
                trial.selected.await()
                fail("Unexpected BLE payload")
            }, { selected, _, _ -> route = selected })
        assertEquals(Route.LAN, route)
        assertEquals(400L, currentTime)
    }

    @Test fun noExtraMeasurementWhenUnavailableOrSmall() = runTest {
        val probe = LanSample(40_000_000, 3_000_000, false, { error("unexpected burst") })
        assertEquals(Route.LAN, choose(probe))
        assertEquals(Route.LAN, choose(probe.copy(direct = true), available = false))
        assertEquals(Route.LAN, choose(probe.copy(direct = true), size = MIB.toLong()))
    }

    @Test fun optionalTimeoutIsNotAnOutage() = runTest {
        val probe = LanSample(40_000_000, 900_000, true, { awaitCancellation() })
        assertEquals(Route.LAN, choose(probe))
        assertEquals(350L, currentTime)
        assertEquals(Route.LAN, choose(probe.copy(refine = { throw SocketTimeoutException() })))
    }

    @Test fun cancellationAndMismatchedSessionStopTheBurst() = runTest {
        val started = CompletableDeferred<Unit>()
        var released = 0
        val sample = LanSample(40_000_000, 2_000_000, true,
            { started.complete(Unit); awaitCancellation() }, { released++ })
        val job = launch { choose(sample) }
        started.await()
        job.cancelAndJoin()
        try {
            choose(sample.copy(refine = { throw PeerChanged() }))
            fail("Mismatched session")
        } catch (_: PeerChanged) {}
        assertEquals(2, released)
    }
}
