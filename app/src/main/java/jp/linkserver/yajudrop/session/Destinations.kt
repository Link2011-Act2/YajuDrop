package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.transfer.Peer
import jp.linkserver.yajudrop.transfer.Route

/** Discovery hints group advertisements, never authorize a transfer. */
internal fun destinations(lan: Discovery, quick: Discovery, filter: Route?,
    nearby: Discovery = Discovery(Route.NEARBY)): List<Peer> {
    val peers = when (filter) {
        Route.LAN -> lan.peers
        Route.NEARBY -> nearby.peers
        Route.QUICK_SHARE -> quick.peers
        null -> {
            val local = lan.peers.filter { it.yaju && it.discoveryId.isNotEmpty() }
                .mapTo(hashSetOf()) { it.discoveryId }
            lan.peers + (nearby.peers + quick.peers).filterNot { it.yaju && it.discoveryId in local }
        }
    }
    return peers.sortedByDescending { it.yaju }
}

// Only YajuDrop sessions promise periodic announcements. Missing two must
// eventually reveal the Nearby path if the other device left this LAN.
internal fun Discovery.expireLan(now: Long) = copy(peers = peers.filter {
    it.route != Route.LAN || it.discoveryId.isEmpty() || now - it.lastSeen < 60_000
})
