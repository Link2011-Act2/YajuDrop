package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.transfer.Peer
import jp.linkserver.yajudrop.transfer.Route

/** Discovery hints group advertisements, never authorize a transfer. */
internal fun destinations(lan: Discovery, quick: Discovery, filter: Route?,
    nearby: Discovery = Discovery(Route.NEARBY), mta: Discovery = Discovery(Route.MTA)): List<Peer> {
    val peers = when (filter) {
        Route.LAN -> lan.peers
        Route.NEARBY -> nearby.peers
        Route.QUICK_SHARE -> quick.peers
        Route.MTA -> mta.peers
        null -> {
            // Keep LAN first, then Nearby. A public Quick Share endpoint can
            // still reach the device if neither dedicated route is available.
            val seen = hashSetOf<String>()
            (lan.peers + nearby.peers + quick.peers + mta.peers).filter {
                !it.yaju || it.discoveryId.isEmpty() || seen.add(it.discoveryId)
            }
        }
    }
    return peers.sortedByDescending { it.yaju }
}

// Only YajuDrop sessions promise periodic announcements. Missing two must
// eventually reveal the Nearby path if the other device left this LAN.
internal fun Discovery.expireLan(now: Long) = copy(peers = peers.filter {
    it.route != Route.LAN || it.discoveryId.isEmpty() || now - it.lastSeen < 60_000
})
