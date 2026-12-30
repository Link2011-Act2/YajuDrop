package jp.linkserver.yajudrop.transfer.quickshare

import jp.linkserver.yajudrop.transfer.Peer

internal class SharePeers(private val publish: (Peer) -> Unit, private val withdraw: (String) -> Unit) {
    private val entries = linkedMapOf<Pair<Boolean, String>, Peer>()
    private var shown = emptyList<Peer>()

    fun found(peer: Peer) {
        entries[peer.direct to peer.address] = peer
        if (entries.size > 128) entries.remove(entries.keys.first())
        refresh()
    }

    fun lost(direct: Boolean, id: String) {
        entries.remove(direct to id)
        refresh()
    }

    fun removeRoute(direct: Boolean) {
        entries.keys.removeAll { it.first == direct }
        refresh()
    }

    fun clear() {
        entries.clear()
        shown = emptyList()
    }

    private fun refresh() {
        val visible = entries.values.toList().asReversed().sortedByDescending { it.direct }
            .distinctBy { it.quickTarget.ifEmpty { it.key } }.distinctBy { it.key }
        shown.filter { old -> visible.none { it.key == old.key } }.forEach { withdraw(it.address) }
        visible.filter { it !in shown }.forEach(publish)
        shown = visible
    }
}
