package jp.linkserver.yajudrop.transfer.quickshare

import jp.linkserver.yajudrop.session.Discovery
import jp.linkserver.yajudrop.session.destinations
import jp.linkserver.yajudrop.transfer.Route
import jp.linkserver.yajudrop.transfer.quickshare.independent.Advertisement
import jp.linkserver.yajudrop.transfer.sendOriginals
import org.junit.Assert.*
import org.junit.Test

class SharePeersTest {
    private val local = LinkRoles.advertise(Endpoint.encode("Phone"), false)
    private val slot = Advertisement.parse(Advertisement.slot("abcd", local))
    private val compatible = quickPeer(checkNotNull(Advertisement.publicName(slot.info)), slot.id, LinkRoles.target(slot.info))
    private val stock = quickPeer("Phone", "pure", "")
    private val direct = compatible.copy(route = Route.NEARBY, direct = true, address = "ble")
    private val quick = Discovery(Route.QUICK_SHARE).withPeer(stock).withPeer(compatible)
    private val nearby = Discovery(Route.NEARBY).withPeer(direct)
    private val lan = Discovery(Route.LAN)

    @Test fun independentAdvertisementKeepsSessionAndWrapping() {
        assertEquals(LinkRoles.discoveryId(LinkRoles.target(local)), compatible.discoveryId)
        assertTrue(compatible.yaju)
        assertFalse(compatible.sendOriginals(true))
        assertTrue(stock.sendOriginals(true))
    }

    @Test fun preferDirectAndRestoreCompatibleWhenLost() {
        assertEquals(listOf(direct, stock), destinations(lan, quick, null, nearby))
        assertEquals(listOf(compatible, stock), destinations(lan, quick, null))
        assertEquals(quick.peers, destinations(lan, quick, Route.QUICK_SHARE, nearby))
    }

    @Test fun endpointIdIsScopedToItsService() {
        val sameId = stock.copy(address = direct.address)
        val public = Discovery(Route.QUICK_SHARE).withPeer(sameId)
        assertEquals(listOf(direct, sameId), destinations(lan, public, null, nearby))
    }
}
