package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.R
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

    @Test fun nearbyAndStockWithTheSameNameRemainIndependent() {
        val stock = Discovery(Route.QUICK_SHARE).withPeer(Peer(Route.QUICK_SHARE, "Phone", "stock"))
        val direct = quickPeer.copy(route = Route.NEARBY, direct = true)
        val nearby = Discovery(Route.NEARBY).withPeer(direct)
        assertEquals(R.string.peer_nearby, direct.labelRes)
        assertEquals(R.string.peer_lan, lanPeer.labelRes)
        assertEquals(R.string.route_lan, lanPeer.copy(yajuModel = false).labelRes)
        assertEquals(R.string.route_quick, stock.peers.single().labelRes)
        assertEquals(listOf(direct), destinations(lan, stock, Route.NEARBY, nearby))
        assertEquals(stock.peers, destinations(lan, stock, Route.QUICK_SHARE, nearby))
        assertEquals(listOf(lanPeer) + stock.peers, destinations(lan, stock, null, nearby))
        assertEquals(listOf(direct) + stock.peers, destinations(Discovery(Route.LAN), stock, null, nearby))
    }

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
