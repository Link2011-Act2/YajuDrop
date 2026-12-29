package jp.linkserver.yajudrop.session

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.lan.*
import jp.linkserver.yajudrop.transfer.nearby.NearbyTransport
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.concurrent.atomic.AtomicLong

data class Discovery(
    val route: Route, val starting: Boolean = false, val ready: Boolean = false,
    val local: Peer? = null, val peers: List<Peer> = emptyList(), val warning: String? = null,
    val waitingForWifi: Boolean = false,
)

class NetworkHub(
    private val context: Context,
    private val scope: CoroutineScope,
    private val prefs: Preferences,
    private val busy: () -> Boolean,
    private val visible: () -> Boolean,
) {
    private val pendingOffer = MutableStateFlow<Incoming?>(null)
    val incoming = pendingOffer.asStateFlow()
    private val receivers = Route.entries.associateWith { Receiver(it) }
    private val lan = receivers.getValue(Route.LAN)
    private val nearby = receivers.getValue(Route.NEARBY)
    val lanState = lan.state.asStateFlow()
    val nearbyState = nearby.state.asStateFlow()
    private var search: Job? = null
    private var searching: Route? = null

    fun connection(route: Route) = receivers.getValue(route).connection

    init {
        scope.launch {
            incoming.collectLatest { item ->
                if (item != null) {
                    delay(70000)
                    dismiss(item)
                }
            }
        }
        val manager = context.getSystemService(ConnectivityManager::class.java)
        manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) = refresh(false)
            override fun onAvailable(network: Network) = refresh(true)
            private fun refresh(available: Boolean) {
                scope.launch {
                    if (!lan.enabled || !visible()) return@launch
                    if (busy()) lan.restartRequired = true
                    else if (!available) lan.stop(wifiUnavailable())
                    else if (!lan.state.value.starting) lan.start()
                }
            }
        })
    }

    private fun wifiUnavailable() = Discovery(Route.LAN, waitingForWifi = true, warning = "Wi-Fiに接続してください")

    /** The send filter never owns either receiver. A missing permission disables only its route. */
    fun listen(allowed: Set<Route>, searchRoute: Route?, refresh: Route? = null) {
        if (!visible() || busy()) return
        searching = searchRoute
        for ((route, receiver) in receivers) {
            receiver.enabled = route in allowed
            when {
                !receiver.enabled -> receiver.stop()
                receiver.needsStart() -> receiver.start()
                route == refresh && receiver.state.value.ready && incoming.value == null -> {
                    if (route == Route.NEARBY) stopScan()
                    else {
                        receiver.state.update { it.copy(peers = emptyList(), warning = null) }
                        if ((receiver.connection as? LanTransport)?.rediscover() != true) receiver.start()
                    }
                }
            }
        }
        syncDiscovery()
    }

    fun stop() {
        searching = null
        receivers.values.forEach {
            it.enabled = false
            it.stop()
        }
    }

    fun onBackground(activeRoute: Route?) {
        searching = null
        for ((route, receiver) in receivers) {
            if (busy() && route == activeRoute) {
                receiver.restartRequired = true
                receiver.connection?.stopAdvertising()
            } else {
                receiver.enabled = false
                receiver.stop()
            }
        }
    }

    fun refreshIfNeeded(completed: Route?) {
        if (!visible() || busy()) return
        for ((route, receiver) in receivers) {
            if (receiver.enabled && (receiver.restartRequired || route == Route.NEARBY && completed == route)) {
                receiver.start()
            }
        }
    }

    fun claim(item: Incoming) = pendingOffer.compareAndSet(item, null)

    fun dismiss(item: Incoming? = incoming.value) {
        if (item != null && claim(item)) item.reject()
    }

    fun stopSearch() {
        searching = null
        stopScan()
    }

    private fun stopScan() {
        search?.cancel()
        search = null
        val transport = nearby.connection as? NearbyTransport ?: return
        transport.stopDiscovery()
        nearby.state.update { it.copy(peers = emptyList(), warning = null) }
    }

    private fun syncDiscovery() {
        val transport = nearby.connection as? NearbyTransport ?: return
        if (searching != Route.NEARBY || !visible() || busy()) {
            stopScan()
        } else if (!transport.scanning) {
            search = scope.launch {
                try {
                    transport.discover()
                } catch (_: Exception) {
                    if (isActive && nearby.connection === transport) nearby.state.update {
                        it.copy(warning = "周辺の端末を検索できません")
                    }
                }
            }
        }
    }

    /** A route can be restarted without cancelling an offer or discarding peers on the other route. */
    private inner class Receiver(private val route: Route) {
        val state = MutableStateFlow(Discovery(route))
        var enabled = false
        var restartRequired = false
        @Volatile var connection: Transport? = null
            private set
        private val generation = AtomicLong()
        private var starting: Job? = null
        private var startingNearby: NearbyTransport? = null
        private var alias: String? = null

        fun needsStart() = alias != prefs.options.value.alias || restartRequired ||
            (connection == null && !state.value.starting)

        fun stop(next: Discovery = Discovery(route)) {
            generation.incrementAndGet()
            restartRequired = false
            alias = null
            if (route == Route.NEARBY) stopScan()
            startingNearby?.close()
            startingNearby = null
            starting?.cancel()
            incoming.value?.takeIf { it.peer.route == route }?.let(::dismiss)
            connection?.close()
            connection = null
            state.value = next
        }

        fun start() {
            stop()
            val token = generation.get()
            val name = prefs.options.value.alias
            alias = name
            state.value = Discovery(route, starting = true)

            fun found(peer: Peer) {
                state.update { current ->
                    if (token != generation.get() || peer.route != route) return@update current
                    val peers = current.peers
                    val position = peers.indexOfFirst { it.key == peer.key }
                    val next = if (position == -1) (peers + peer).takeLast(64)
                        else peers.toMutableList().apply { set(position, peer) }
                    current.copy(peers = next)
                }
            }
            fun warn(msg: String) {
                state.update { if (token == generation.get()) it.copy(warning = msg) else it }
            }
            fun pending(item: Incoming): Boolean {
                if (item.peer.route != route || token != generation.get() || !visible() || busy()) return false
                if (!pendingOffer.compareAndSet(null, item)) return false
                if (token != generation.get() || !visible() || busy()) {
                    claim(item)
                    return false
                }
                return true
            }
            starting = scope.launch {
                var transport: Transport? = null
                try {
                    val local = if (route == Route.LAN) {
                        val listener = LanTransport(context, name, ::found, ::pending, ::warn) {
                            scope.launch failure@{
                                if (token != generation.get()) return@failure
                                if (busy()) restartRequired = true
                                else stop(Discovery(route, warning = "受信が停止しました"))
                            }
                        }
                        transport = listener
                        withContext(Dispatchers.IO) { listener.start() }
                    } else {
                        val listener = NearbyTransport(context, name, ::found, { id ->
                            state.update {
                                if (token != generation.get()) it
                                else it.copy(peers = it.peers.filterNot { p -> p.address == id })
                            }
                        }, ::pending)
                        transport = listener
                        startingNearby = listener
                        listener.start()
                        startingNearby = null
                        null
                    }
                    ensureActive()
                    connection = transport
                    if (!visible()) transport.stopAdvertising()
                    state.update { it.copy(local = local, starting = false, ready = true) }
                    if (route == Route.NEARBY) syncDiscovery()
                } catch (e: Exception) {
                    // A stale Nearby stop would tear down the new app-wide advertisement too.
                    if (transport !is NearbyTransport || token == generation.get()) {
                        transport?.close()
                        if (transport === startingNearby) startingNearby = null
                    }
                    if (isActive && token == generation.get()) {
                        state.value = if (e is java.net.NoRouteToHostException) wifiUnavailable()
                        else Discovery(route, warning = when {
                            e is SecurityException -> "設定で付近のデバイスへのアクセスを許可してください"
                            route == Route.NEARBY -> "BluetoothとWi-Fi、位置情報の設定を確認してください"
                            else -> "接続できません。Wi-Fiを確認してください"
                        })
                    }
                }
            }
        }
    }

    fun connect(ip: String, port: Int, pin: String? = null, selected: (Peer) -> Unit) {
        val transport = lan.connection as? LanTransport ?: return
        fun stillSelecting() = transport === lan.connection && searching == Route.LAN &&
            visible() && !busy() && incoming.value == null
        scope.launch {
            try {
                val peer = transport.register(ip, port, pin)
                if (stillSelecting()) {
                    lan.state.update { it.copy(warning = null) }
                    selected(peer)
                }
            } catch (_: Exception) {
                if (stillSelecting()) lan.state.update {
                    it.copy(warning = "接続できません。相手のIPアドレスと受信設定を確認してください")
                }
            }
        }
    }
}
