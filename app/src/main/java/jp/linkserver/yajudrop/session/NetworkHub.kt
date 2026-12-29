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
    val route: Route? = null, val receiving: Boolean = false, val starting: Boolean = false,
    val local: Peer? = null, val peers: List<Peer> = emptyList(), val warning: String? = null,
)

class NetworkHub(
    private val context: Context,
    private val scope: CoroutineScope,
    private val prefs: Preferences,
    private val busy: () -> Boolean,
    private val offer: (Incoming) -> Boolean,
) {
    val state = MutableStateFlow(Discovery())
    val incoming = MutableStateFlow<Incoming?>(null)
    private val generation = AtomicLong()
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private var starting: Job? = null
    @Volatile var connection: Transport? = null
        private set

    init {
        manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) = refresh(false)
            override fun onAvailable(network: Network) = refresh(true)
            private fun refresh(available: Boolean) {
                scope.launch {
                    val current = state.value
                    if (current.route == Route.LAN && !busy() && !current.starting) {
                        if (available) start(current.receiving)
                        else {
                            stop()
                            state.value = Discovery(Route.LAN, current.receiving, warning = "Wi-Fiに接続してください")
                        }
                    }
                }
            }
        })
    }

    fun stop() {
        generation.incrementAndGet()
        starting?.cancel()
        dismiss()
        connection?.close()
        connection = null
        state.value = Discovery()
    }

    fun dismiss() {
        incoming.getAndUpdate { null }?.reject()
    }

    fun start(receiving: Boolean) {
        if (busy()) return
        stop()
        val token = generation.get()
        val opts = prefs.options.value
        state.value = Discovery(opts.route, receiving, starting = true)
        fun found(peer: Peer) {
            if (token == generation.get()) state.update { current ->
                val peers = current.peers
                val position = peers.indexOfFirst { it.key == peer.key }
                val next = if (position == -1) (peers + peer).takeLast(64)
                    else peers.toMutableList().apply { set(position, peer) }
                current.copy(peers = next)
            }
        }
        fun warn(msg: String) {
            if (token == generation.get()) state.update { it.copy(warning = msg) }
        }
        fun pending(item: Incoming): Boolean {
            if (token != generation.get() || !receiving || busy() || !offer(item)) return false
            if (!incoming.compareAndSet(null, item)) return false
            scope.launch {
                delay(70000)
                if (incoming.compareAndSet(item, null)) item.reject()
            }
            return true
        }
        starting = scope.launch {
            var transport: Transport? = null
            try {
                val local = if (opts.route == Route.LAN) {
                    val lan = LanTransport(context, opts.alias, ::found, ::pending, ::warn)
                    transport = lan
                    withContext(Dispatchers.IO) { lan.start() }
                } else {
                    val nearby = NearbyTransport(context, opts.alias, ::found, { id ->
                        if (token == generation.get()) state.update {
                            it.copy(peers = it.peers.filterNot { p -> p.address == id })
                        }
                    }, ::pending, ::warn)
                    transport = nearby
                    nearby.start(receiving)
                    null
                }
                ensureActive()
                connection = transport
                state.update { it.copy(local = local, starting = false) }
            } catch (e: Exception) {
                if (transport !is NearbyTransport || token == generation.get()) transport?.close()
                if (isActive && token == generation.get()) {
                    state.value = Discovery(warning = when (e) {
                        is SecurityException -> "設定で付近のデバイスへのアクセスを許可してください"
                        is java.net.NoRouteToHostException -> "Wi-Fiに接続してください"
                        else -> if (opts.route == Route.NEARBY) "BluetoothとWi-Fi、位置情報の設定を確認してください"
                            else "接続できません。Wi-Fiを確認してください"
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
