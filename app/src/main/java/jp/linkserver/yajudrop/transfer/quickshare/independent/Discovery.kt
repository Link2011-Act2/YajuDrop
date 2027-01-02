package jp.linkserver.yajudrop.transfer.quickshare.independent

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.*
import androidx.core.content.ContextCompat
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.SystemClock
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.quickshare.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Suppress("DEPRECATION")
@SuppressLint("MissingPermission")
internal class Discovery(
    private val context: Context,
    private val scope: CoroutineScope,
    private val id: String,
    private val local: ByteArray,
    private val found: (Peer) -> Unit,
    private val lost: (String) -> Unit,
    private val failed: () -> Unit,
    private val stopped: () -> Unit,
    private val accept: (Wire) -> Unit,
) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val lock = context.getSystemService(WifiManager::class.java)?.createMulticastLock("QuickShare")
    private val ble = BleDiscovery(context, scope, id, local, accept)
    private val signal = FastInitiation(context, local, {}) {
        if (!ble.listening) ble.advertise()
    }
    private var server: ServerSocket? = null
    private var search: Search? = null
    val scanning get() = search != null
    private var advertising = false
    private var classicStarted = false
    private val classicScan = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!scanning || intent.action != BluetoothDevice.ACTION_FOUND) return
            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            val name = intent.getStringExtra(BluetoothDevice.EXTRA_NAME)
            val record = runCatching { Advertisement.classic(name.orEmpty()) }.getOrNull()
                ?: runCatching { Advertisement.classic(device.name.orEmpty()) }.getOrNull()
            if (record == null) return
            remember(record.id, record.info) { it.classic = device }
        }
    }
    private val registration = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(info: NsdServiceInfo) = Unit
        override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
            scope.launch { if (advertising && !ble.listening) stopped() }
        }
        override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
        override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
    }

    suspend fun start() {
        advertising = true
        val listener = ServerSocket()
        server = listener
        withContext(Dispatchers.IO) { listener.bind(InetSocketAddress(0)) }
        scope.launch(Dispatchers.IO) {
            while (isActive && !listener.isClosed) {
                try {
                    val socket = listener.accept()
                    try {
                        val wire = Wire(socket)
                        withContext(Dispatchers.Main.immediate) {
                            if (advertising) accept(wire) else wire.close()
                        }
                    } catch (e: Exception) {
                        socket.close()
                        ensureActive()
                        continue
                    }
                } catch (_: Exception) {
                    if (!listener.isClosed) scope.launch { if (advertising) stopped() }
                    break
                }
            }
        }
        runCatching { lock?.acquire() }
        ble.start()
        // The independent receiver only uses incoming wake-up hints to retry
        // failed advertising. A working advertiser needs no second BLE scan.
        scope.launch {
            delay(2000)
            if (advertising && !ble.listening) signal.start()
        }
        val info = NsdServiceInfo().apply {
            serviceName = Advertisement.name(id)
            serviceType = Advertisement.SERVICE
            port = listener.localPort
            setAttribute("n", Advertisement.encode(local))
        }
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration)
        } catch (e: RuntimeException) {
            if (!ble.listening) throw e
        }
    }

    private class Target(val peer: Peer, val remote: String, val info: ByteArray) {
        var serviceName: String? = null
        @Volatile var lan: InetSocketAddress? = null
        @Volatile var classic: BluetoothDevice? = null
        @Volatile var le: BluetoothDevice? = null
        var last = SystemClock.elapsedRealtime()
    }
    private val targets = ConcurrentHashMap<String, Target>()

    private fun remember(remote: String, info: ByteArray, update: (Target) -> Unit) {
        if (remote == id || remote.length != 4) return
        val alias = Advertisement.publicName(info) ?: return
        val key = Advertisement.encode(remote.toByteArray() + info)
        val known = targets[key]
        if (known == null && targets.size >= 64) return
        val target = known ?: Target(quickPeer(alias, key, LinkRoles.target(info)), remote, info)
        update(target)
        target.last = SystemClock.elapsedRealtime()
        targets[key] = target
        if (known == null) {
            linkTrace { "independent found lan=${target.lan != null} classic=${target.classic != null}" }
            found(target.peer)
        }
    }

    // Older NSD implementations allow one outstanding resolution. Stopping
    // discovery doesn't cancel it. Let selection reuse the result in flight.
    private var resolving: Pair<String, Deferred<NsdServiceInfo?>>? = null

    private suspend fun resolveOnce(request: NsdServiceInfo) = withContext(Dispatchers.Main.immediate) {
        resolving?.let { (name, pending) ->
            if (!pending.isCompleted) {
                val service = pending.await()
                if (name == request.serviceName) return@withContext service
            }
        }
        val pending = scope.async {
            val result = CompletableDeferred<NsdServiceInfo?>()
            nsd.resolveService(request, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, code: Int) { result.complete(null) }
                override fun onServiceResolved(info: NsdServiceInfo) { result.complete(info) }
            })
            withTimeoutOrNull(5000) { result.await() }
        }
        resolving = request.serviceName to pending
        pending.await()
    }

    private suspend fun resolve(request: NsdServiceInfo, visible: () -> Boolean): NsdServiceInfo? {
        // NSD can still be busy releasing the preceding search.
        repeat(3) { attempt ->
            if (attempt > 0) delay(400L * attempt)
            if (!visible()) return null
            val service = resolveOnce(request)
            if (service?.host != null && service.attributes["n"] != null) return service
        }
        return null
    }

    private fun NsdServiceInfo.localAddress(): InetSocketAddress? {
        val address = host ?: return null
        if (address.isLoopbackAddress || !(address.isSiteLocalAddress || address.isLinkLocalAddress)) return null
        return InetSocketAddress(address, port)
    }

    private inner class Search : NsdManager.DiscoveryListener {
        private val requests = Channel<NsdServiceInfo>(32)
        private val visible = mutableSetOf<String>()
        val job = scope.launch {
            launch {
                // A Classic inquiry is finite. Keep refreshing it while the picker is
                // open, including when the first inquiry belonged to another app.
                // Give BLE and LAN the first chance before sharing airtime with inquiry.
                delay(3000)
                // Avoid starting an inquiry just as the user selects a visible
                // peer. Still search for Classic-only receivers in a long scan.
                if (targets.isNotEmpty()) delay(5000)
                while (isActive) {
                    if (search !== this@Search) break
                    runCatching {
                        if (adapter?.isDiscovering == false) classicStarted = adapter.startDiscovery()
                    }
                    delay(16000)
                }
            }
            launch {
                while (isActive) {
                    delay(5000)
                    for ((key, target) in targets) if (target.lan == null &&
                        SystemClock.elapsedRealtime() - target.last > 30000) {
                        targets.remove(key)
                        lost(key)
                    }
                }
            }
            for (request in requests) {
                if (request.serviceName !in visible) continue
                try {
                    val service = resolve(request) { request.serviceName in visible }
                    if (service == null) {
                        visible.remove(request.serviceName)
                        continue
                    }
                    if (request.serviceName !in visible) continue
                    val bytes = Advertisement.decode(service.attributes["n"]?.decodeToString() ?: continue)
                    val remote = Advertisement.id(Advertisement.decode(request.serviceName))
                    val address = service.localAddress() ?: continue
                    remember(remote, bytes) {
                        it.serviceName = request.serviceName
                        it.lan = address
                    }
                } catch (_: RuntimeException) { ensureActive() }
            }
        }
        override fun onServiceFound(info: NsdServiceInfo) {
            if (info.serviceName == Advertisement.name(id)) return
            scope.launch {
                if (search === this@Search && visible.size < 128 && visible.add(info.serviceName) &&
                    requests.trySend(info).isFailure) visible.remove(info.serviceName)
            }
        }
        override fun onServiceLost(info: NsdServiceInfo) {
            scope.launch {
                if (search !== this@Search) return@launch
                visible.remove(info.serviceName)
                for ((key, target) in targets) if (target.serviceName == info.serviceName) {
                    target.serviceName = null
                    target.lan = null
                    if (target.le == null && target.classic == null) { targets.remove(key); lost(key) }
                }
            }
        }
        override fun onStartDiscoveryFailed(type: String, code: Int) {
            scope.launch { if (search === this@Search && !ble.scanning) failed() }
        }
        override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
        override fun onDiscoveryStarted(type: String) = Unit
        override fun onDiscoveryStopped(type: String) = Unit
    }

    fun search() {
        if (scanning) return
        targets.clear()
        val next = Search()
        search = next
        signal.signal()
        runCatching {
            ContextCompat.registerReceiver(context, classicScan, IntentFilter(BluetoothDevice.ACTION_FOUND),
                ContextCompat.RECEIVER_EXPORTED)
        }
        ble.scan { device, record ->
            if (search === next) remember(record.id, record.info) {
                it.le = device
                record.mac?.let { mac -> it.classic = adapter?.getRemoteDevice(mac) }
            }
        }
        runCatching { nsd.discoverServices(Advertisement.SERVICE, NsdManager.PROTOCOL_DNS_SD, next) }
            .onFailure { if (!ble.scanning) failed() }
    }

    fun stopSearch() {
        val old = search ?: return
        search = null
        old.job.cancel()
        runCatching { nsd.stopServiceDiscovery(old) }
        signal.stopSignal()
        runCatching { context.unregisterReceiver(classicScan) }
        if (classicStarted) runCatching { adapter?.cancelDiscovery() }
        classicStarted = false
        ble.stopScan()
        // Keep selected addresses while the pipeline stages files.
    }

    // A quick selection (especially on retry) can stop browsing between the
    // first BLE packet and the matching DNS-SD result. Check only this endpoint
    // before committing a whole file to Bluetooth. Never match by display name.
    private suspend fun findLan(target: Target): InetSocketAddress? {
        val found = CompletableDeferred<NsdServiceInfo?>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                val remote = runCatching { Advertisement.id(Advertisement.decode(info.serviceName)) }.getOrNull()
                if (remote == target.remote) found.complete(info)
            }
            override fun onStartDiscoveryFailed(type: String, code: Int) { found.complete(null) }
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
            override fun onServiceLost(info: NsdServiceInfo) = Unit
        }
        return try {
            withTimeoutOrNull(3500) {
                nsd.discoverServices(Advertisement.SERVICE, NsdManager.PROTOCOL_DNS_SD, listener)
                val request = found.await() ?: return@withTimeoutOrNull null
                val service = resolve(request) { true } ?: return@withTimeoutOrNull null
                val info = Advertisement.decode(service.attributes.getValue("n").decodeToString())
                if (!info.contentEquals(target.info)) return@withTimeoutOrNull null
                service.localAddress()?.also { linkTrace { "independent LAN resolved after selection" } }
            }
        } catch (_: RuntimeException) {
            currentCoroutineContext().ensureActive()
            null
        } finally {
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }

    suspend fun connect(peer: Peer): Pair<String, Wire> {
        val target = targets[peer.address]?.takeIf { it.peer == peer } ?: throw PeerChanged()
        return target.remote to connect(target)
    }

    private suspend fun connect(target: Target): Wire {
        (target.lan ?: findLan(target))?.let { address ->
            val socket = Socket()
            try {
                socket.connect(address, 3500)
                return Wire(socket)
            } catch (e: Exception) {
                socket.close()
                if (target.le == null && target.classic == null) throw e
            }
        }
        target.classic?.let { device ->
            runCatching { if (adapter?.isDiscovering == true) adapter.cancelDiscovery() }
            val service = UUID.nameUUIDFromBytes(Endpoint.SERVICE.toByteArray())
            val socket = device.createInsecureRfcommSocketToServiceRecord(service)
            try {
                coroutineScope {
                    val timeout = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                        try { delay(9000) } finally { if (isActive || !socket.isConnected) socket.close() }
                    }
                    try { socket.connect() } finally { timeout.cancel() }
                }
                return Wire(socket.inputStream, socket.outputStream, Wire.BLUETOOTH, release = socket::close)
            } catch (_: Exception) {
                socket.close()
                currentCoroutineContext().ensureActive()
            }
        }
        return ble.connect(target.le ?: throw PeerChanged(), target.remote, target.info)
    }

    fun stop() {
        stopSearch()
        advertising = false
        signal.stop()
        ble.stop()
        runCatching { nsd.unregisterService(registration) }
        runCatching { server?.close() }
        server = null
        if (lock?.isHeld == true) lock.release()
    }
}
