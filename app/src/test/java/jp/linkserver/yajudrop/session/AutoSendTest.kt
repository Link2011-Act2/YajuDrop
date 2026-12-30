package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException

class AutoSendTest {
    private val routes = mutableListOf<Route>()
    private var lanOffers = 0
    private var quickOffers = 0

    private fun run(
        lan: () -> Long = { 10L }, quick: Long = 20, beforeLan: () -> Unit = {},
        afterLan: () -> Unit = {}, beforeQuick: () -> Unit = {}, afterQuick: () -> Unit = {},
        compare: Boolean = true,
    ) = runBlocking {
        autoSend(compare, {}, { lan() }, { started ->
            beforeLan()
            started()
            lanOffers++
            afterLan()
        }, { trial ->
            if (trial != null) {
                trial.elapsed.complete(quick)
                trial.selected.await()
            }
            beforeQuick()
            quickOffers++
            afterQuick()
        }) { route, _, _ -> routes += route }
    }

    @Test fun smallerElapsedWinsWithoutDuplicateOffers() {
        run()
        run(quick = 5)
        assertEquals(listOf(Route.LAN, Route.QUICK_SHARE), routes)
        assertEquals(1, lanOffers)
        assertEquals(1, quickOffers)
    }

    @Test fun preRequestFailureCanSwitchOnce() {
        run(beforeLan = { throw ConnectException() })
        assertEquals(listOf(Route.LAN, Route.QUICK_SHARE), routes)
        assertEquals(0, lanOffers)
        assertEquals(1, quickOffers)
    }

    @Test fun lostRadioBeforeOfferUsesLan() {
        run(quick = 2, beforeQuick = { throw LinkUnavailable() })
        assertEquals(listOf(Route.QUICK_SHARE, Route.LAN), routes)
        assertEquals(1, lanOffers)
        assertEquals(0, quickOffers)
    }

    @Test fun neverRepeatAnOfferOnAnotherTransport() {
        for (error in listOf(Rejected(), Busy(), TransferStopped(), SocketTimeoutException())) {
            assertThrows(error.javaClass) { run(afterLan = { throw error }) }
            assertThrows(error.javaClass) { run(quick = 1, afterQuick = { throw error }) }
        }
        assertEquals(4, lanOffers)
        assertEquals(4, quickOffers)
    }

    @Test fun identityChangesAndCancellationAreTerminal() {
        assertThrows(PeerChanged::class.java) { run(lan = { throw PeerChanged() }) }
        assertThrows(SSLHandshakeException::class.java) { run(beforeLan = { throw SSLHandshakeException("identity") }) }
        assertThrows(CancellationException::class.java) { run(beforeLan = { throw CancellationException() }) }
        assertEquals(0, lanOffers + quickOffers)
    }

    @Test fun oldEndpointsUseNoProbe() {
        run(compare = false, lan = { error("unexpected probe") }, beforeLan = { throw ConnectException() })
        assertEquals(1, quickOffers)
    }

    @Test fun preflightIdentityMismatchIsNotAConnectionFailure() {
        assertThrows(PeerChanged::class.java) {
            runBlocking {
                autoSend(true, {}, { 12 }, { fail() }, { throw PeerChanged() }) { _, _, _ -> fail() }
            }
        }
    }

    @Test fun preflightTimeoutNeedsNoSecondOffer() {
        run(lan = { throw SocketTimeoutException() })
        assertEquals(listOf(Route.QUICK_SHARE), routes)
        assertEquals(0, lanOffers)
        assertEquals(1, quickOffers)
    }

    @Test fun sampleIsBoundToItsPacket() {
        val packet = LinkSample.packet()
        assertTrue(LinkSample.isRequest(packet))
        assertFalse(LinkSample.isRequest(packet.copyOf(packet.size - 1)))
        val ack = LinkSample.ack(LinkSample.id(packet))
        assertTrue(LinkSample.isAck(ack))
        assertEquals(LinkSample.id(packet), LinkSample.ackId(ack))
        assertNotEquals(LinkSample.id(LinkSample.packet()), LinkSample.ackId(ack))
        assertFalse(LinkSample.isAck(ack + 0.toByte()))
    }

    @Test fun stalledMeasurementDoesNotHoldTheUpload() = runBlocking {
        withTimeout(2000) {
            autoSend(true, {}, { 100 }, { it() }, { awaitCancellation() }) { route, _, _ ->
                assertEquals(Route.LAN, route)
            }
        }
    }
}
