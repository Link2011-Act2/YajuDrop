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
    val route: Route? = null, val starting: Boolean = false,
    val local: Peer? = null, val peers: List<Peer> = emptyList(), val warning: String? = null,
) {
    val waitingForWifi get() = route == Route.LAN && !starting && local == null
    val ready get() = !starting && (local != null || route == Route.NEARBY)
}

class NetworkHub(
    private val context: Context,
    private val scope: CoroutineScope,
    private val prefs: Preferences,
    private val busy: () -> Boolean,
    private val visible: () -> Boolean,
) {
    val state = MutableStateFlow(Discovery())
    private val pendingOffer = MutableStateFlow<Incoming?>(null)
    val incoming = pendingOffer.asStateFlow()
    private val generation = AtomicLong()
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private var starting: Job? = null
    private var startingNearby: NearbyTransport? = null
    private var search: Job? = null
    private var searchRequested = false
    private var alias: String? = null
    private var restartRequired = false
    @Volatile var connection: Transport? = null
        private set

    init {
        scope.launch {
            incoming.collectLatest { item ->
                if (item != null) {
                    delay(70000)
                    dismiss(item)
                }
            }
        }
        manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) = refresh(false)
            override fun onAvailable(network: Network) = refresh(true)
            private fun refresh(available: Boolean) {
                scope.launch {
                    val current = state.value
                    if (current.route != Route.LAN || !visible() && !busy()) return@launch
                    if (busy()) {
                        restartRequired = true
                    } else if (!current.starting || !available) {
                        if (available) listen(searchRequested, refresh = true)
                        else {
                            stop()
                            state.value = Discovery(Route.LAN, warning = "Wi-Fiに接続してください")
                        }
                    }
                }
            }
        })
    }

    fun stop() {
        generation.incrementAndGet()
        restartRequired = false
        search?.cancel()
        alias = null
        startingNearby?.close()
        startingNearby = null
        starting?.cancel()
        dismiss()
        connection?.close()
        connection = null
        state.value = Discovery()
    }

    fun onBackground(action: Action?) {
        if (!busy() || (action != Action.SEND && action != Action.RECEIVE)) {
            stop()
            return
        }
        restartRequired = true
        connection?.stopAdvertising()
    }

    fun refreshIfNeeded(action: Action) {
        val nearbyTransfer = connection is NearbyTransport && (action == Action.SEND || action == Action.RECEIVE)
        if (restartRequired || nearbyTransfer) listen(searchRequested, refresh = true)
    }

    fun claim(item: Incoming) = pendingOffer.compareAndSet(item, null)

    fun dismiss(item: Incoming? = incoming.value) {
        if (item != null && claim(item)) item.reject()
    }

    fun stopSearch() {
        searchRequested = false
        syncDiscovery()
    }

    private fun syncDiscovery() {
        val nearby = connection as? NearbyTransport ?: return
        if (!searchRequested) {
            search?.cancel()
            nearby.stopDiscovery()
            state.update { it.copy(peers = emptyList(), warning = null) }
        } else if (!nearby.scanning) {
            search = scope.launch {
                try {
                    nearby.discover()
                } catch (_: Exception) {
                    if (isActive && connection === nearby) state.update {
                        it.copy(warning = "周辺の端末を検索できません")
                    }
                }
            }
        }
    }

    /** Keep one foreground receiver. Only the Nearby scan depends on the file selection. */
    fun listen(searching: Boolean, refresh: Boolean = false) {
        if (!visible() || busy()) return
        searchRequested = searching
        val opts = prefs.options.value
        if (!refresh && opts.route == state.value.route && opts.alias == alias &&
            (connection != null || state.value.starting)) {
            syncDiscovery()
            return
        }
        stop()
        val token = generation.get()
        alias = opts.alias
        state.value = Discovery(opts.route, starting = true)
        fun found(peer: Peer) {
            state.update { current ->
                if (token != generation.get()) return@update current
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
            if (token != generation.get() || !visible() || busy()) return false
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
                val local = if (opts.route == Route.LAN) {
                    val lan = LanTransport(context, opts.alias, ::found, ::pending, ::warn) {
                        scope.launch failure@{
                            if (token != generation.get()) return@failure
                            if (busy()) restartRequired = true
                            else {
                                stop()
                                state.value = Discovery(warning = "受信が停止しました")
                            }
                        }
                    }
                    transport = lan
                    withContext(Dispatchers.IO) { lan.start() }
                } else {
                    val nearby = NearbyTransport(context, opts.alias, ::found, { id ->
                        if (token == generation.get()) state.update {
                            it.copy(peers = it.peers.filterNot { p -> p.address == id })
                        }
                    }, ::pending)
                    transport = nearby
                    startingNearby = nearby
                    nearby.start()
                    startingNearby = null
                    null
                }
                ensureActive()
                connection = transport
                if (!visible()) transport.stopAdvertising()
                state.update { it.copy(local = local, starting = false) }
                syncDiscovery()
            } catch (e: Exception) {
                // Nearby's stop calls apply to the entire app. A newer scan may already have started.
                if (transport !is NearbyTransport || token == generation.get()) {
                    transport?.close()
                    if (transport === startingNearby) startingNearby = null
                }
                if (isActive && token == generation.get()) {
                    state.value = if (e is java.net.NoRouteToHostException) {
                        Discovery(Route.LAN, warning = "Wi-Fiに接続してください")
                    } else Discovery(warning = when {
                        e is SecurityException -> "設定で付近のデバイスへのアクセスを許可してください"
                        opts.route == Route.NEARBY -> "BluetoothとWi-Fi、位置情報の設定を確認してください"
                        else -> "接続できません。Wi-Fiを確認してください"
                    })
                }
            }
        }
    }

    fun connect(ip: String, port: Int, pin: String? = null, selected: (Peer) -> Unit) {
        val lan = connection as? LanTransport ?: return
        scope.launch {
            try {
                val peer = lan.register(ip, port, pin)
                if (lan === connection && !busy()) selected(peer)
            } catch (_: Exception) {
                if (lan === connection) state.update { it.copy(warning = "接続できません。相手のIPアドレスと受信設定を確認してください") }
            }
        }
    }
}
