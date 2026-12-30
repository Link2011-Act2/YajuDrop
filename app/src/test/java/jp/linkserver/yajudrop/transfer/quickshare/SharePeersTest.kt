package jp.linkserver.yajudrop.transfer.quickshare

import jp.linkserver.yajudrop.transfer.Peer
import jp.linkserver.yajudrop.transfer.Route
import org.junit.Assert.*
import org.junit.Test

class SharePeersTest {
    private val visible = mutableMapOf<String, Peer>()
    private val roster = SharePeers({ visible[it.address] = it }, { visible.remove(it) })
    private val stock = Peer(Route.QUICK_SHARE, "Phone", "system")
    private val compatible = stock.copy(address = "shared", quickTarget = "session")
    private val direct = compatible.copy(address = "private", direct = true)

    @Test fun preferDirectAndRestoreCompatibleWhenLost() {
        roster.found(stock)
        roster.found(compatible)
        roster.found(direct)
        assertEquals(setOf(stock, direct), visible.values.toSet())
        roster.lost(true, direct.address)
        assertEquals(setOf(stock, compatible), visible.values.toSet())
    }

    @Test fun lateCompatibilityEventsDoNotReplaceTheDedicatedPath() {
        roster.found(direct)
        roster.found(compatible)
        roster.lost(false, compatible.address)
        assertEquals(listOf(direct), visible.values.toList())
        roster.removeRoute(true)
        assertTrue(visible.isEmpty())
    }

    @Test fun endpointIdIsScopedToItsService() {
        val sameId = stock.copy(address = direct.address)
        roster.found(sameId)
        roster.found(direct)
        assertEquals(direct, visible[direct.address])
        roster.removeRoute(true)
        assertEquals(sameId, visible[direct.address])
        roster.clear()
        visible.clear()
        roster.found(direct)
        roster.lost(true, direct.address)
        assertTrue(visible.isEmpty())
    }
}
