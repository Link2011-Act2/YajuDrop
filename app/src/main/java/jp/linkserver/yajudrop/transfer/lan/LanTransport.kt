package jp.linkserver.yajudrop.transfer.lan

import jp.linkserver.yajudrop.R
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.quickshare.DirectLink
import jp.linkserver.yajudrop.transfer.quickshare.linkTrace
import kotlinx.coroutines.*
import java.net.*
import java.util.concurrent.ConcurrentHashMap

class LanTransport(
    private val context: Context,
    private val alias: String,
    private val found: (Peer) -> Unit,
    private val offer: (Incoming) -> Boolean,
    private val withdraw: (Incoming) -> Unit,
    private val problem: (String) -> Unit,
    private val expire: () -> Unit,
    private val stopped: () -> Unit,
) : Transport {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var lock: WifiManager.MulticastLock? = null
    private var multicast: MulticastSocket? = null
    private var listening: Job? = null
    private var server: LocalServer? = null
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private val group = InetAddress.getByName(GROUP)
    private lateinit var client: LocalClient
    val me get() = server?.me

    internal fun start(link: LanLink, discoveryId: String): Peer {
        val address = link.address
        val id = androidIdentity()
        fun startServer(port: Int) = LocalServer(id, alias, address, port, found, offer, { stopped() }, withdraw, discoveryId) {
            DirectLink.capability(context) != null
        }
        val host = try { startServer(PORT) } catch (_: BindException) { startServer(0) }
        server = host
        client = LocalClient(host.me, id, link.network.socketFactory)
        host.start()
        try {
            val network = NetworkInterface.getByInetAddress(address)
            if (link.wifi) {
                lock = context.applicationContext.getSystemService(WifiManager::class.java)
                    ?.createMulticastLock("YajuDrop:discovery")?.also { it.acquire() }
            }
            val socket = MulticastSocket(null)
            multicast = socket
            socket.reuseAddress = true
            val systemRouting = try {
                link.network.bindSocket(socket)
                false
            } catch (failure: SocketException) {
                // A VPN may forbid explicit Network binding but allow local traffic
                // through system routes. No request has been sent at this point.
                val cm = context.getSystemService(ConnectivityManager::class.java)
                if (cm.getNetworkCapabilities(cm.activeNetwork)
                        ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) throw failure
                client = LocalClient(host.me, id)
                true
            }
            socket.bind(InetSocketAddress(PORT))
            socket.networkInterface = network
            socket.timeToLive = 1
            socket.joinGroup(InetSocketAddress(group, PORT), network)
            listening = scope.launch { listen(socket, host.me, systemRouting) }
            scope.launch {
                while (isActive) {
                    announce(socket, host.me, true)
                    delay(25000)
                    expire()
                }
            }
        } catch (_: Exception) {
            closeMulticast()
            problem(context.getString(R.string.lan_discovery_unavailable))
        }
        return host.me
    }

    private fun announce(socket: MulticastSocket, peer: Peer, active: Boolean) {
        val bytes = peer.json().put("announce", active).toString().toByteArray()
        try {
            socket.send(DatagramPacket(bytes, bytes.size, group, PORT))
        } catch (_: java.io.IOException) {
            if (!socket.isClosed) problem(context.getString(R.string.lan_discovery_failed))
        }
    }

    private suspend fun listen(socket: MulticastSocket, local: Peer, systemRouting: Boolean) {
        val buf = ByteArray(8192)
        while (currentCoroutineContext().isActive) {
            val packet = DatagramPacket(buf, buf.size)
            try {
                socket.receive(packet)
            } catch (_: java.io.IOException) {
                if (!socket.isClosed) problem(context.getString(R.string.lan_discovery_stopped))
                return
            }
            if (!packet.address.isLocal()) continue
            val host = packet.address.hostAddress ?: continue
            val json = runCatching { jsonObject(String(buf, 0, packet.length, Charsets.UTF_8)) }.getOrNull() ?: continue
            val peer = runCatching { json.peer(host) }.getOrNull() ?: continue
            if (peer.fingerprint == local.fingerprint) continue
            found(peer)
            if (json.optBoolean("announce") && pending.size < 8 && pending.add(host)) {
                scope.launch {
                    try {
                        // HTTPS registration through a VPN can advertise its gateway
                        // as our server. Reply on the multicast interface instead.
                        if (systemRouting) announce(socket, local, false)
                        else found(client.register(host, peer.port, peer.fingerprint))
                    } catch (_: Exception) {
                        if (isActive) announce(socket, local, false)
                    } finally {
                        delay(2500)
                        pending.remove(host)
                    }
                }
            }
        }
    }

    fun rediscover(): Boolean {
        if (listening?.isActive != true) return false
        val socket = multicast?.takeUnless { it.isClosed } ?: return false
        val peer = me ?: return false
        scope.launch { announce(socket, peer, true) }
        return true
    }

    suspend fun register(host: String, port: Int, pin: String? = null) =
        client.register(host, port, pin).also { require(it.fingerprint != me?.fingerprint); found(it) }

    internal suspend fun sample(peer: Peer, extended: Boolean): LanSample {
        val supported = extended && DirectLink.capability(context) != null
        val result = client.sample(peer, supported) { msg -> linkTrace { msg } }
        return if (extended && !supported) result.copy(direct = false) else result
    }
    internal suspend fun sendGuarded(peer: Peer, payload: Outgoing, events: TransferEvents, onRequest: () -> Unit) =
        client.send(peer, payload, events, onRequest)

    override suspend fun send(peer: Peer, payload: Outgoing, events: TransferEvents) =
        client.send(peer, payload, events)

    private fun closeMulticast() {
        multicast?.close()
        lock?.takeIf { it.isHeld }?.release()
        lock = null
    }

    override fun stopAdvertising() {
        scope.cancel()
        closeMulticast()
        server?.stopAdvertising()
    }

    override fun close() {
        stopAdvertising()
        server?.close()
        server = null
    }
}
