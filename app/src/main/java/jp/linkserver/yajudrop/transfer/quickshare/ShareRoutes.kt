package jp.linkserver.yajudrop.transfer.quickshare

import android.content.Context
import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.*

/** Each Play services client owns one advertisement and one discovery service ID. */
internal class ShareRoutes(
    context: Context, alias: String, local: ByteArray, onFound: (Peer) -> Unit, onLost: (String) -> Unit,
    onOffer: (Incoming) -> Boolean, onWithdraw: (Incoming) -> Unit,
    onSearchFailure: () -> Unit, onStop: () -> Unit,
) : RadioTransport {
    private val live = mutableMapOf<Boolean, QuickShareTransport>()
    private val peers = SharePeers(onFound, onLost)
    private val radios = listOf(true, false).associateWith { direct ->
        QuickShareTransport(context, alias, peers::found, { peers.lost(direct, it) },
            onOffer, onWithdraw, { if (!scanning) onSearchFailure() }, {
                live.remove(direct)
                peers.removeRoute(direct)
                onStop()
            }, direct, local)
    }

    override val scanning get() = live.values.any { it.scanning }
    val stockReady get() = live.containsKey(false)

    override suspend fun start() = coroutineScope {
        radios.map { (direct, radio) ->
            async {
                try {
                    // Avoid racing the two Play services registrations on cold start.
                    if (!direct) delay(650)
                    radio.start()
                    live[direct] = radio
                } catch (e: Exception) {
                    ensureActive()
                    radio.close()
                }
            }
        }.awaitAll()
        if (live.isEmpty()) throw TransferStopped()
    }

    override suspend fun discover() {
        // The stock service can be cached before our own endpoint is found.
        // Give the dedicated scan a head start without delaying a direct match.
        for (direct in listOf(true, false)) {
            if (!direct && live[true]?.scanning == true) delay(1_800)
            val radio = live[direct] ?: continue
            try {
                radio.discover(signal = !scanning)
            } catch (e: TransferStopped) {
                // The other service can still provide results.
            }
        }
        if (!scanning) throw TransferStopped()
    }

    override fun stopDiscovery() {
        radios.values.forEach { it.stopDiscovery() }
        peers.clear()
    }

    override fun stopAdvertising() {
        radios.values.forEach { it.stopAdvertising() }
        peers.clear()
    }

    override suspend fun send(peer: Peer, payload: Outgoing, events: TransferEvents) {
        send(peer, payload, events, null)
    }

    suspend fun send(peer: Peer, payload: Outgoing, events: TransferEvents, trial: QuickTrial?) {
        val radio = withContext(Dispatchers.Main.immediate) { live[peer.direct] } ?: throw TransferStopped()
        radio.send(peer, payload, events, trial)
    }

    override fun close() {
        radios.values.forEach { it.close() }
        live.clear()
        peers.clear()
    }
}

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
