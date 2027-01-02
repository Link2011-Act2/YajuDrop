package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException

@OptIn(ExperimentalCoroutinesApi::class)
class AutoSendTest {
    private val lan = Peer(Route.LAN, "tablet", "192.0.2.1", yajuModel = true, discoveryId = "shared")
    private val peer = Peer(Route.NEARBY, lan.alias, "ble", direct = true, discoveryId = lan.discoveryId)
    private val routes = mutableListOf<Route>()
    private var lanOffers = 0
    private var quickOffers = 0
    private var probes = 0

    private suspend fun send(
        bytes: Long = 32L shl 20,
        compare: Boolean = true,
        sample: suspend () -> Long = { 1_000_000L },
        find: suspend () -> Peer? = { peer },
        beforeLan: suspend () -> Unit = {},
        afterLan: suspend () -> Unit = {},
        beforeQuick: suspend () -> Unit = {},
        afterQuick: suspend () -> Unit = {},
        direct: Boolean = true,
        available: Boolean = true,
        preferLan: Boolean = false,
    ) = autoSend(bytes, compare, {
        probes++
        LanSample(sample())
    }, { started ->
        beforeLan()
        started()
        lanOffers++
        afterLan()
    }, find, { target, trial ->
        assertEquals(peer, target)
        beforeQuick()
        trial.ready.complete(direct)
        trial.selected.await()
        quickOffers++
        afterQuick()
    }, { route, _, _ -> routes += route }, { available }, preferLan = preferLan)

    @Test fun highBandLanSurvivesSlowProbeAndOptimisticRadioEstimate() = runTest {
        send(bytes = 83_304_288, preferLan = true, sample = { delay(700); 116_348_698L },
            beforeQuick = { fail("Unexpected Bluetooth connection") })
        assertEquals(listOf(Route.LAN), routes)
        assertEquals(1, lanOffers)
    }

    @Test fun highBandLanStillFallsBackBeforeOfferAndChecksIdentity() = runTest {
        fails<PeerChanged> { send(preferLan = true, sample = { throw PeerChanged() }) }
        send(preferLan = true, sample = { throw SocketTimeoutException() })
        assertEquals(listOf(Route.NEARBY), routes)
        assertEquals(1, quickOffers)
    }

    private suspend inline fun <reified T : Exception> fails(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected " + T::class.java.simpleName)
        } catch (e: Exception) {
            if (e !is T) throw e
        }
    }

    @Test fun fastLanWinsWithoutDuplicateOffers() = runTest {
        send()
        assertEquals(0L, currentTime)
        assertEquals(listOf(Route.LAN), routes)
        assertEquals(1, lanOffers)
        assertEquals(0, quickOffers)
    }

    @Test fun preRequestFailureCanSwitchOnce() = runTest {
        send(beforeLan = { throw ConnectException() })
        assertEquals(listOf(Route.LAN, Route.NEARBY), routes)
        assertEquals(0, lanOffers)
        assertEquals(1, quickOffers)
    }

    @Test fun lostRadioBeforeOfferUsesLan() = runTest {
        send(sample = { delay(700); 42 }, beforeQuick = { throw LinkUnavailable() })
        assertEquals(1, lanOffers)
        assertEquals(0, quickOffers)
    }

    @Test fun neverRepeatAnOfferOnAnotherTransport() = runTest {
        for (error in listOf(Rejected(), Busy(), TransferStopped(), SocketTimeoutException(), EOFException())) {
            fails<IOException> { send(afterLan = { throw error }) }
            fails<IOException> { send(sample = { throw ConnectException() }, afterQuick = { throw error }) }
        }
        assertEquals(5, lanOffers)
        assertEquals(5, quickOffers)
    }

    @Test fun identityChangesAndCancellationAreTerminal() = runTest {
        fails<PeerChanged> { send(sample = { throw PeerChanged() }) }
        fails<SSLHandshakeException> { send(beforeLan = { throw SSLHandshakeException("identity") }) }
        fails<CancellationException> { send(beforeLan = { throw CancellationException() }) }
        fails<Rejected> { send(beforeLan = { throw Rejected() }) }
        fails<ConnectException> { send(sample = { throw ConnectException().apply { initCause(PeerChanged()) } }) }
        assertEquals(0, lanOffers + quickOffers)
    }

    @Test fun oldEndpointsUseNoProbe() = runTest {
        send(compare = false, beforeLan = { throw ConnectException() })
        assertEquals(0, probes)
        assertEquals(1, quickOffers)
    }

    @Test fun preflightIdentityMismatchIsNotAConnectionFailure() = runTest {
        fails<PeerChanged> { send(sample = { delay(500); 12 }, beforeQuick = { throw PeerChanged() }) }
        assertEquals(0, lanOffers + quickOffers)
    }

    @Test fun changedIdentityWhilePreparingDirectIsTerminal() = runTest {
        fails<PeerChanged> { send(sample = { 200_000_000 }, beforeQuick = { throw PeerChanged() }) }
        assertEquals(0, lanOffers + quickOffers)
    }

    @Test fun nearbyOnlyStaysASingleDestination() {
        val targets = destinations(Discovery(Route.LAN), Discovery(Route.QUICK_SHARE), null,
            Discovery(Route.NEARBY, peers = listOf(peer)))
        assertEquals(listOf(peer), targets)
        assertFalse(targets.single().canUseNearby())
    }

    @Test fun preflightTimeoutNeedsNoSecondOffer() = runTest {
        send(sample = { throw SocketTimeoutException() }, beforeLan = { fail("LAN retried") })
        assertEquals(listOf(Route.NEARBY), routes)
        assertEquals(1, quickOffers)
    }

    @Test fun sampleIsBoundToItsPacket() {
        val packet = LinkSample.packet()
        assertTrue(LinkSample.isRequest(packet))
        assertFalse(LinkSample.isRequest(packet.copyOf(packet.size - 1)))
        assertFalse(LinkSample.isRequest(packet + 0.toByte()))
        val ack = LinkSample.ack(LinkSample.id(packet))
        assertTrue(LinkSample.isAck(ack))
        assertEquals(LinkSample.id(packet), LinkSample.ackId(ack))
        assertNotEquals(LinkSample.id(LinkSample.packet()), LinkSample.ackId(ack))
        assertFalse(LinkSample.isAck(ack + 0.toByte()))
    }

    @Test fun stalledMeasurementDoesNotHoldTheUpload() = runTest {
        var released = false
        send(sample = { delay(420); 1 }, beforeQuick = {
            try { awaitCancellation() } finally { released = true }
        })
        assertTrue(released)
        assertEquals(420L, currentTime)
        assertEquals(1, lanOffers)
    }

    @Test fun lateBleCanWinWhileLanIsPending() = runTest {
        var cancelled = false
        send(sample = { try { awaitCancellation() } finally { cancelled = true } },
            find = { delay(800); peer })
        assertTrue(cancelled)
        assertEquals(980L, currentTime)
        assertEquals(1, quickOffers)
        assertEquals(0, lanOffers)
    }

    @Test fun lanIdentityFailureRacingRadioReadinessIsTerminal() = runTest {
        fails<PeerChanged> {
            send(sample = {
                try { awaitCancellation() } finally { throw PeerChanged() }
            })
        }
        assertEquals(0, quickOffers + lanOffers)
    }

    @Test fun discoveryImmediatelyBeforeAndAfterLanFailure() = runTest {
        for (at in listOf(499L, 501L)) {
            val arrived = CompletableDeferred<Peer>()
            launch { delay(at); arrived.complete(peer) }
            send(sample = { delay(500); throw ConnectException() },
                find = { arrived.await() }, beforeQuick = { delay(10) })
        }
        assertEquals(2, quickOffers)
        assertEquals(0, lanOffers)
    }

    @Test fun lanOnlyIsNotDelayedEvenOnSlowLink() = runTest {
        send(sample = { delay(650); 400_000_000 }, find = { awaitCancellation() }, available = false)
        assertEquals(650L, currentTime)
        assertEquals(1, lanOffers)
    }

    @Test fun missingRadioAfterLanFailureHasFiniteDeadline() = runTest {
        fails<ConnectException> { send(sample = { throw ConnectException() }, find = { awaitCancellation() }) }
        assertEquals(4000L, currentTime)
        fails<ConnectException> { send(sample = { throw ConnectException() }, find = { null }) }
        assertEquals(4000L, currentTime)
        assertEquals(0, lanOffers + quickOffers)
    }

    @Test fun bothUnreachable() = runTest {
        fails<LinkUnavailable> {
            send(sample = { throw ConnectException() }, beforeQuick = { throw LinkUnavailable() })
        }
        assertEquals(0, lanOffers + quickOffers)
    }

    @Test fun radioTimeoutDoesNotInvalidateSlowButReachableLan() = runTest {
        send(sample = { delay(800); 20_000_000 }, beforeQuick = { throw SocketTimeoutException() })
        assertEquals(1, lanOffers)
        assertEquals(0, quickOffers)
    }

    @Test fun cancelledComparisonClosesBothPaths() = runTest {
        val started = CompletableDeferred<Unit>()
        var closed = 0
        val task = launch {
            send(sample = { try { awaitCancellation() } finally { closed++ } },
                beforeQuick = { started.complete(Unit); try { awaitCancellation() } finally { closed++ } })
        }
        started.await()
        task.cancelAndJoin()
        assertEquals(2, closed)
        assertEquals(0, lanOffers + quickOffers)
    }

    @Test fun smallFilesSkipProbesAndLargeFilesNeedDirectSupport() = runTest {
        send(bytes = 4096)
        assertEquals(0, probes)
        send(sample = { 200_000_000L }, direct = false)
        send(sample = { 200_000_000L })
        assertEquals(listOf(Route.LAN, Route.LAN, Route.NEARBY), routes)
        assertEquals(2, lanOffers)
        assertEquals(1, quickOffers)
    }

    @Test fun fastLanSkipsSpeculativeBluetoothSocket() = runTest {
        send(bytes = MIB.toLong(), sample = { delay(275); 1 }, beforeQuick = { fail("Unnecessary connection") })
        send(sample = { delay(160); 1 }, beforeQuick = { fail("Unnecessary connection") })
        assertEquals(435L, currentTime)
        assertEquals(2, lanOffers)
    }

    @Test fun lanStartsImmediatelyWhilePendingSocketClosesWithoutAnOffer() = runTest {
        var connected = false
        autoSend(32L * MIB, true, { delay(230); LanSample(1_000_000) }, { start ->
            start()
            assertEquals(230L, currentTime)
            delay(500)
        }, { peer }, { _, trial ->
            trial.opening.set(true)
            delay(400)
            connected = true
            assertTrue(trial.selected.isCancelled)
            trial.selected.await()
            fail("Duplicate offer")
        }, { route, _, _ -> assertEquals(Route.LAN, route) })
        assertTrue(connected)
        assertEquals(730L, currentTime)
    }

    @Test fun lanCompletionDoesNotWaitForAnUnfinishedConnect() = runTest {
        var closedAt = 0L
        autoSend(32L * MIB, true, { delay(230); LanSample(1_000_000) },
            { start -> start(); delay(1200) }, { peer }, { _, trial ->
                trial.opening.set(true)
                try { awaitCancellation() } finally { closedAt = currentTime }
            }, { route, _, _ -> assertEquals(Route.LAN, route) })
        assertEquals(1430L, closedAt)
        assertEquals(1430L, currentTime)
    }

    @Test fun cancelDuringSocketDrainClosesBothPaths() = runTest {
        var closed = 0
        val sending = launch {
            autoSend(32L * MIB, true, { delay(230); LanSample(1_000_000) },
                { start ->
                    start()
                    try { awaitCancellation() } finally { closed++ }
                }, { peer }, { _, trial ->
                    trial.opening.set(true)
                    try { awaitCancellation() } finally { closed++ }
                }, { route, _, _ -> assertEquals(Route.LAN, route) })
        }
        delay(400)
        assertEquals(0, closed)
        sending.cancelAndJoin()
        assertEquals(2, closed)
        assertEquals(400L, currentTime)
    }

    @Test fun earlyRadioFailureCanRecoverOnlyBeforeAnOffer() = runTest {
        nearbyFirst({ throw LinkUnavailable() }) { lanOffers++; true }
        fails<LinkUnavailable> { nearbyFirst({ throw LinkUnavailable() }) { false } }
        for (supported in listOf(true, false)) {
            fails<LinkUnavailable> {
                nearbyFirst({ trial ->
                    trial.ready.complete(supported)
                    trial.selected.await()
                    quickOffers++
                    throw LinkUnavailable()
                }) { lanOffers++; true }
            }
        }
        for (error in listOf(PeerChanged(), Rejected(), EOFException(), SSLHandshakeException("pin"))) {
            fails<IOException> { nearbyFirst({ throw error }) { lanOffers++; true } }
        }
        fails<CancellationException> { nearbyFirst({ throw CancellationException() }) { lanOffers++; true } }
        assertEquals(1, lanOffers)
        assertEquals(2, quickOffers)
    }

    @Test fun tapFollowsOnlyThePinnedDeviceWhenTheRouteChanges() {
        val target = lan.copy(canCompare = true, fingerprint = "A".repeat(64))
        val radio = Discovery(Route.NEARBY, peers = listOf(peer)).alternativeFor(target)!!
        assertEquals(target.fingerprint, radio.fingerprint)
        val state = Discovery(Route.LAN, peers = listOf(target))
        assertEquals(target, state.lanForRadio(radio))
        assertNull(state.lanForRadio(radio.copy(fingerprint = "C".repeat(64))))
    }

    @Test fun reverseFallbackRequiresUniquePinnedSession() {
        val candidate = lan.copy(canCompare = true, fingerprint = "A".repeat(64))
        val state = Discovery(Route.LAN, peers = listOf(candidate))
        assertEquals(candidate, state.lanForRadio(peer))
        assertNull(state.lanForRadio(peer.copy(discoveryId = "another")))
        assertNull(state.lanForRadio(peer.copy(alias = "other")))
        assertNull(state.lanForRadio(peer.copy(direct = false)))
        assertNull(state.lanForRadio(peer.copy(route = Route.QUICK_SHARE)))
        assertNull(state.copy(peers = listOf(candidate, candidate.copy(address = "other"))).lanForRadio(peer))
        assertNull(state.copy(peers = listOf(candidate.copy(fingerprint = ""))).lanForRadio(peer))
        assertNull(state.copy(peers = listOf(candidate.copy(canCompare = false))).lanForRadio(peer))
    }

    @Test fun sameNameIsNotIdentityAndAmbiguityIsRejected() {
        val state = Discovery(Route.NEARBY, peers = listOf(peer))
        assertEquals(peer, state.alternativeFor(lan))
        assertNull(state.alternativeFor(lan.copy(discoveryId = "other")))
        assertNull(state.alternativeFor(lan.copy(discoveryId = "")))
        assertNull(state.alternativeFor(lan.copy(alias = "another")))
        assertNull(state.copy(peers = listOf(peer, peer.copy(address = "other"))).alternativeFor(lan))
        assertNull(state.alternativeFor(lan.copy(route = Route.NEARBY)))
        assertNull(state.alternativeFor(lan.copy(yajuModel = false)))
    }
}
