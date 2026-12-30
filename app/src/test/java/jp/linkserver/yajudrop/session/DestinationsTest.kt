package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.lan.*
import jp.linkserver.yajudrop.transfer.quickshare.*
import org.junit.Assert.*
import org.junit.Test

class DestinationsTest {
    private val target = LinkRoles.target(LinkRoles.advertise(Endpoint.encode("Phone"), false))
    private val session = LinkRoles.discoveryId(target)
    private val quickPeer = Peer(Route.QUICK_SHARE, "Phone", "abcd", quickTarget = target, discoveryId = session)
    private val lanPeer = Peer(Route.LAN, "Phone", "127.0.0.1", PORT, "A".repeat(64),
        yajuModel = true, discoveryId = session)
    private val lan = Discovery(Route.LAN).withPeer(lanPeer)
    private val quick = Discovery(Route.QUICK_SHARE).withPeer(quickPeer)

    @Test fun matchingSessionPrefersLanOnlyInAutomaticMode() {
        assertEquals(lanPeer, lanPeer.json().peer(lanPeer.address))
        assertEquals(listOf(lanPeer), destinations(lan, quick, null))
        assertEquals(listOf(quickPeer), destinations(lan, quick, Route.QUICK_SHARE))
        assertEquals(listOf(lanPeer), destinations(lan, quick, Route.LAN))
        assertEquals(listOf(quickPeer), destinations(Discovery(Route.LAN), quick, null))
    }

    @Test fun staleLocalSessionRevealsQuickShare() {
        val local = lan.withPeer(lanPeer.copy(lastSeen = 5000))
        assertEquals(Route.LAN, destinations(local.expireLan(55_000), quick, null).single().route)
        assertEquals(quickPeer, destinations(local.expireLan(65_000), quick, null).single())
    }

    @Test fun identicalNamesDoNotIdentifyDevices() {
        val stock = Peer(Route.QUICK_SHARE, lanPeer.alias, "stock")
        val other = lanPeer.json().put("deviceModel", "Phone").peer("127.0.0.2")
        assertFalse(other.yaju)
        assertEquals("", other.discoveryId)
        val peers = destinations(lan.withPeer(other), quick.withPeer(stock), null)
        assertEquals(listOf(lanPeer, other, stock), peers)
    }

    @Test fun missingOrMalformedSessionKeepsBothChoices() {
        for (id in listOf("", "invalid", LinkRoles.discoveryId("other"))) {
            val peer = lanPeer.json().put("yajuSession", id).peer(lanPeer.address)
            assertTrue(peer.yaju)
            assertEquals(2, destinations(Discovery(Route.LAN).withPeer(peer), quick, null).size)
        }
    }
}
