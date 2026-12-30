package jp.linkserver.yajudrop.transfer.quickshare

import jp.linkserver.yajudrop.session.Discovery
import jp.linkserver.yajudrop.transfer.Peer
import jp.linkserver.yajudrop.transfer.Route
import org.junit.Assert.*
import org.junit.Test

class LinkRolesTest {
    private val host = LinkRoles.advertise(Endpoint.encode("Sender"), legacy = false)
    private val client = LinkRoles.advertise(Endpoint.encode("受信者"), legacy = true)
    private val large = 8L * 1024 * 1024

    @Test fun sameNameKeepsBothAppsWhileReannouncementReplacesOnlyTheOldEndpoint() {
        val stock = Peer(Route.QUICK_SHARE, "Phone", "stock")
        val app = stock.copy(address = "old", quickTarget = LinkRoles.target(host))
        val fresh = app.copy(address = "new")
        val found = Discovery(Route.QUICK_SHARE).withPeer(stock).withPeer(app)
        assertEquals(listOf(app, stock), found.peers)
        assertEquals(listOf(fresh, stock), found.withPeer(fresh).peers)
        assertEquals(listOf(app.copy(address = "stock")), found.withPeer(app.copy(address = "stock")).peers)
    }

    @Test fun publicNameAloneCannotRedirectASelectedTransfer() {
        val stock = Endpoint.encode("受信者")
        val target = LinkRoles.target(client)
        assertTrue(target.isNotEmpty())
        assertTrue(LinkRoles.target(host).isNotEmpty())
        assertTrue(LinkRoles.accepts(target, client.copyOf()))
        assertFalse(LinkRoles.accepts(target, LinkRoles.advertise(stock, legacy = true)))
        assertFalse(LinkRoles.accepts(target, stock))
        assertFalse(LinkRoles.accepts("", client))
        assertTrue(LinkRoles.accepts("", stock))
        assertFalse(LinkRoles.accepts("", LinkRoles.callback(client)))
        assertEquals("", LinkRoles.target(client.dropLast(1).toByteArray()))
    }

    @Test fun onlyLargeDirectTransfersToAnOptedInClientUseTheHint() {
        val stock = Endpoint.encode("受信者")
        assertNull(LinkRoles.invite(host, stock, large, false))
        assertNull(LinkRoles.invite(stock, client, large, false))
        assertNull(LinkRoles.invite(client, host, large, false))
        assertNull(LinkRoles.invite(host, client, large - 1, false))
        assertNull(LinkRoles.invite(host, client, large, true))
        assertNull(LinkRoles.invite(host, LinkRoles.callback(client), large, false))
        assertFalse(LinkRoles.isClient(client + byteArrayOf(0)))
        assertFalse(LinkRoles.isClient(client.copyOf(17)))
        assertEquals("受信者", Endpoint.name(LinkRoles.callback(client)))
    }

    @Test fun invitationMatchesBothTemporaryEndpointIds() {
        val hint = checkNotNull(LinkRoles.invite(host, client, large, false))
        assertEquals(12, hint.size)
        val sender = checkNotNull(LinkRoles.sender(client, hint))
        assertTrue(LinkRoles.matches(host, sender))
        assertFalse(LinkRoles.matches(client, sender))
        assertFalse(LinkRoles.matches(host.copyOf().apply { this[1]++ }, sender))
        assertNull(LinkRoles.sender(client.copyOf().apply { this[2]++ }, hint))
        assertNull(LinkRoles.sender(client, hint.copyOf(11)))
        assertNull(LinkRoles.sender(client, hint.copyOf(13)))
        assertFalse(LinkRoles.isCallback(client))
        assertTrue(LinkRoles.isCallback(LinkRoles.callback(client)))
    }
}
