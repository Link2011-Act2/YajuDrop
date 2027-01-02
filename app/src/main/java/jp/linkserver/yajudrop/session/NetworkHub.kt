package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.R
import android.content.Context
import android.net.ConnectivityManager
import android.os.SystemClock
import jp.linkserver.yajudrop.data.utf8Prefix
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.lan.*
import jp.linkserver.yajudrop.transfer.quickshare.*
import jp.linkserver.yajudrop.transfer.quickshare.independent.IndependentTransport
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.concurrent.atomic.AtomicLong

data class Discovery(
    val route: Route, val starting: Boolean = false, val ready: Boolean = false,
    val local: Peer? = null, val peers: List<Peer> = emptyList(), val warning: String? = null,
    val retryable: Boolean = true,
) {
    internal fun withPeer(peer: Peer): Discovery {
        // Re-advertising can rotate the endpoint ID while retaining the same
        // session. Never merge by name: stock and YajuDrop may share one.
        val next = peers.toMutableList()
        if (peer.quickTarget.isNotEmpty()) {
            next.removeAll { it.key != peer.key && it.quickTarget == peer.quickTarget }
        }
        val position = next.indexOfFirst { it.key == peer.key }
        if (position < 0) next.add(peer) else next[position] = peer
        if (next.size > 64) next.removeAt(0)
        if (route == Route.QUICK_SHARE) next.sortBy { it.quickTarget.isEmpty() }
        return copy(peers = next)
    }
}

internal fun Peer.canUseNearby() = route == Route.LAN && yaju && discoveryId.isNotEmpty()

internal fun Discovery.alternativeFor(peer: Peer): Peer? {
    if (!peer.canUseNearby()) return null
    val target = peers.singleOrNull {
        it.route == Route.NEARBY && it.direct && it.discoveryId == peer.discoveryId &&
            (it.alias == peer.alias || it.alias == peer.alias.utf8Prefix(13).trim())
    } ?: return null
    return target.copy(fingerprint = peer.fingerprint)
}

// Only a unique, pinned YajuDrop LAN endpoint can replace an unavailable
// radio. A public Quick Share advertisement or a matching name is insufficient.
internal fun Discovery.lanForRadio(peer: Peer): Peer? {
    if (peer.route != Route.NEARBY || !peer.direct || peer.discoveryId.isEmpty()) return null
    val target = peers.singleOrNull { it.route == Route.LAN && it.discoveryId == peer.discoveryId } ?: return null
    if (peer.fingerprint.isNotEmpty() && target.fingerprint != peer.fingerprint) return null
    return target.takeIf {
        it.yaju && it.canCompare && it.fingerprint.length == 64 &&
            (peer.alias == it.alias || peer.alias == it.alias.utf8Prefix(13).trim())
    }
}

class NetworkHub(
    private val context: Context,
    private val scope: CoroutineScope,
    private val prefs: Preferences,
    private val busy: () -> Boolean,
    private val visible: () -> Boolean,
) {
    internal val rotations = MutableSharedFlow<NearbyHint>(extraBufferCapacity = 1,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)

    internal fun rotate(angle: Float, released: Boolean) {
        (connection(Route.NEARBY) as? OpenYjtnpTransport)?.rotate(angle, released)
    }

    internal val playback = MutableSharedFlow<Pair<LogoSignal, Long>>(extraBufferCapacity = 32)

    internal fun show(signal: LogoSignal?) {
        (connection(Route.NEARBY) as? OpenYjtnpTransport)?.show(signal)
    }

    private val pendingOffer = MutableStateFlow<Incoming?>(null)
    val incoming = pendingOffer.asStateFlow()
    private val receivers = Route.entries.associateWith { Receiver(it) }
    private val lan = receivers.getValue(Route.LAN)
    private val quick = receivers.getValue(Route.QUICK_SHARE)
    private val nearby = receivers.getValue(Route.NEARBY)
    val nearbyState = nearby.state.asStateFlow()
    val lanState = lan.state.asStateFlow()
    private val mta = receivers.getValue(Route.MTA)
    val mtaState = mta.state.asStateFlow()
    val quickState = quick.state.asStateFlow()
    private var searching = emptySet<Route>()
    private var advertisement: Pair<String, ByteArray>? = null

    private fun advertisement(name: String): ByteArray {
        advertisement?.takeIf { it.first == name }?.let { return it.second }
        return LinkRoles.advertise(Endpoint.encode(name), android.os.Build.VERSION.SDK_INT <= 30)
            .also { advertisement = name to it }
    }
    private var lanLink: LanLink? = null
    internal val lanNetwork get() = lanLink?.network

    internal fun highBandLan(): Boolean {
        val network = lanLink?.takeIf { it.wifi }?.network ?: return false
        val caps = context.getSystemService(ConnectivityManager::class.java).getNetworkCapabilities(network)
        val wifi = caps?.transportInfo as? android.net.wifi.WifiInfo ?: return false
        return wifi.frequency >= 5000
    }

    fun restoreShareListener() {
        if (!visible() || busy() || !quick.enabled || incoming.value != null) return
        if (quick.needsStart()) quick.start()
    }

    internal fun alternative(peer: Peer): Peer? =
        if (prefs.options.value.automatic) nearbyState.value.alternativeFor(peer) else null

    internal suspend fun awaitNearby(peer: Peer): Peer? {
        val state = nearbyState.first {
            it.alternativeFor(peer) != null || (!it.starting && !it.ready) || it.warning != null
        }
        return state.alternativeFor(peer)
    }

    internal suspend fun awaitLan(peer: Peer): Peer? {
        val receiver = connection(Route.LAN) as? LanTransport ?: return null
        lanState.value.lanForRadio(peer)?.let { return it }
        if (!receiver.rediscover()) return null
        return withTimeoutOrNull(900) {
            lanState.first { it.lanForRadio(peer) != null || !it.ready }.lanForRadio(peer)
        }
    }

    fun connection(route: Route) = receivers.getValue(route).connection

    fun resumeCalibrationScan() = nearby.syncScan()

    init {
        scope.launch {
            incoming.collectLatest { item ->
                if (item != null) {
                    // Play services can switch Wi-Fi as soon as the *control* link
                    // opens. Protect the first offer while the user is deciding too.
                    protectTransfer(item.peer.route)
                    delay(70000)
                    dismiss(item)
                } else if (quick.restartRequired) {
                    // Accepting clears the prompt just before publishing PREPARE.
                    // Leave an accepted transfer in charge of restarting the radio.
                    yield()
                    if (quick.enabled && quick.restartRequired && visible() && !busy() && incoming.value == null) {
                        quick.start()
                    }
                }
            }
        }
        val manager = context.getSystemService(ConnectivityManager::class.java)
        manager.registerNetworkCallback(lanRequest(), LanNetworks { link ->
            scope.launch {
                if (link == lanLink) return@launch
                lanLink = link
                if (!lan.enabled || !visible()) return@launch
                if (busy()) lan.restartRequired = true else lan.start()
            }
        })
    }

    private fun wifiUnavailable() = Discovery(Route.LAN, retryable = false, warning = context.getString(R.string.connect_wifi))

    /** The send filter never owns a receiver. A missing permission disables only its route. */
    fun listen(allowed: Set<Route>, routes: Set<Route>, refresh: Boolean = false) {
        if (!visible() || busy()) return
        val enteringLan = Route.LAN in routes && Route.LAN !in searching
        searching = routes
        for ((route, receiver) in receivers) {
            receiver.enabled = route in allowed
            if (!receiver.enabled) receiver.stop()
        }
        for ((route, receiver) in receivers) {
            if (!receiver.enabled) continue
            when {
                receiver.needsStart() -> receiver.start()
                enteringLan && !refresh -> (receiver.connection as? LanTransport)?.rediscover()
                refresh && (routes.isEmpty() || route in routes) && receiver.state.value.ready && incoming.value == null -> {
                    if (route != Route.LAN) receiver.stopScan()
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
        advertisement = null
        searching = emptySet()
        receivers.values.forEach {
            it.enabled = false
            it.stop()
        }
    }

    fun onBackground(frame: Frame?) {
        advertisement = null
        searching = emptySet()
        for ((route, receiver) in receivers) {
            if (frame?.needsTransport(route) == true) {
                receiver.restartRequired = true
                receiver.connection?.stopAdvertising()
            } else {
                receiver.enabled = false
                receiver.stop()
            }
        }
    }

    fun refreshIfNeeded() {
        if (!visible() || busy()) return
        // Keep working advertisements stable across transfers. Only recreate
        // a listener if it was suspended or the radio process was lost.
        for (receiver in receivers.values) {
            if (receiver.enabled && receiver.restartRequired) {
                receiver.start()
            }
        }
    }

    fun claim(item: Incoming) = pendingOffer.compareAndSet(item, null)

    fun dismiss(item: Incoming? = incoming.value) {
        if (item != null && claim(item)) item.reject()
    }

    // Preserve the current scan subscription across the tap. Restarting it for each
    // candidate both loses advertisements and consumes Android's scan quota.
    fun stopSearch(keepNearby: Boolean = false) {
        searching = if (keepNearby) setOf(Route.NEARBY) else emptySet()
        if (keepNearby) nearby.syncScan() else nearby.stopScan()
        quick.stopScan()
        mta.stopScan()
    }

    internal fun endTransferScan() {
        scope.launch { if (busy() && Route.NEARBY in searching) stopSearch() }
    }

    fun protectTransfer(route: Route?) {
        if (route != Route.LAN || !quick.enabled) return
        if (quick.connection == null && !quick.state.value.starting) return
        quick.stop()
        quick.restartRequired = true
    }

    private fun syncDiscovery() {
        nearby.syncScan()
        quick.syncScan()
        mta.syncScan()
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
        private var startingRadio: RadioTransport? = null
        private var search: Job? = null
        private var alias: String? = null
        private var backend = QuickBackend.AUTO
        private var lastRadioRestart: Long? = null

        fun stopScan() {
            search?.cancel()
            search = null
            val transport = connection as? RadioTransport ?: return
            transport.stopDiscovery()
            state.update { it.copy(peers = emptyList(), warning = null) }
        }

        fun syncScan() {
            val transport = connection as? RadioTransport ?: return
            if (route !in searching || !visible() || (busy() && route != Route.NEARBY)) {
                stopScan()
            } else if (!transport.scanning && search?.isActive != true) {
                search = scope.launch {
                    try {
                        transport.discover()
                        if (route == Route.NEARBY && connection === transport && transport.scanning)
                            state.update { it.copy(warning = null) }
                    } catch (_: Exception) {
                        if (isActive && connection === transport) state.update {
                            it.copy(warning = context.getString(R.string.discovery_failed))
                        }
                    }
                }
            }
        }

        fun needsStart() = alias != prefs.options.value.alias || restartRequired ||
            (route == Route.QUICK_SHARE && backend != prefs.options.value.quickBackendForTest) ||
            (connection == null && !state.value.starting)

        fun stop(next: Discovery = Discovery(route)) {
            generation.incrementAndGet()
            restartRequired = false
            alias = null
            stopScan()
            startingRadio?.close()
            startingRadio = null
            starting?.cancel()
            incoming.value?.takeIf { it.peer.route == route }?.let(::dismiss)
            connection?.close()
            connection = null
            state.value = next
        }

        // A bound secondary process can be reclaimed independently. Recover only
        // its idle listener. Never resubmit a transfer or spin on repeated failures.
        private fun quickShareStopped() {
            val now = SystemClock.elapsedRealtime()
            val recent = lastRadioRestart?.let { now - it < 60_000 } == true
            when {
                busy() -> restartRequired = true
                !enabled || !visible() -> stop()
                recent -> stop(Discovery(route, warning = context.getString(R.string.route_stopped, context.getString(route.titleRes))))
                else -> {
                    lastRadioRestart = now
                    start(recovering = true)
                }
            }
        }

        fun start(recovering: Boolean = false, googleFallback: Boolean = false) {
            // A permission change or Activity recreation can call listen() again
            // while a different route's dialog is still on screen.
            val offered = incoming.value?.peer?.route
            if (route == Route.QUICK_SHARE && offered != null && offered != route) {
                restartRequired = true
                return
            }
            val link = lanLink
            if (route == Route.LAN && link == null) return stop(wifiUnavailable())
            stop()
            val token = generation.get()
            val name = prefs.options.value.alias
            alias = name
            backend = prefs.options.value.quickBackendForTest
            val info = advertisement(name)
            state.value = Discovery(route, starting = true)

            fun found(peer: Peer) {
                val observed = if (route == Route.LAN && peer.discoveryId.isNotEmpty())
                    peer.copy(lastSeen = SystemClock.elapsedRealtime()) else peer
                state.update { current ->
                    if (token != generation.get() || peer.route != route) return@update current
                    current.withPeer(observed)
                }
            }
            fun warn(msg: String) {
                state.update { if (token == generation.get()) it.copy(warning = msg) else it }
            }
            fun tryGoogle(): Boolean {
                if (token != generation.get() || backend != QuickBackend.AUTO || googleFallback ||
                    busy() || incoming.value != null || !visible() || !googleAvailable(context)) return false
                start(googleFallback = true)
                return true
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
                    // Give Play services time to release the dead client's registration.
                    if (recovering) delay(1_000)
                    val local = if (route == Route.LAN) {
                        val listener = LanTransport(context, name, ::found, ::pending, { claim(it) }, ::warn,
                            expire = {
                                val now = SystemClock.elapsedRealtime()
                                state.update { if (token == generation.get()) it.expireLan(now) else it }
                            }) {
                            scope.launch failure@{
                                if (token != generation.get()) return@failure
                                if (busy()) restartRequired = true
                                else stop(Discovery(route, warning = context.getString(R.string.receiver_stopped)))
                            }
                        }
                        transport = listener
                        withContext(Dispatchers.IO) { listener.start(checkNotNull(link), LinkRoles.discoveryId(LinkRoles.target(info))) }
                    } else {
                        fun lost(id: String) {
                            state.update {
                                if (token != generation.get()) it
                                else it.copy(peers = it.peers.filterNot { p -> p.address == id })
                            }
                        }
                        val stopped = { if (token == generation.get()) quickShareStopped() }
                        val listener: RadioTransport = if (route == Route.MTA) {
                            jp.linkserver.yajudrop.transfer.mta.MtaTransport(context, name, ::found, ::lost,
                                ::pending, { claim(it) }, { warn(context.getString(R.string.discovery_failed)) })
                        } else if (route == Route.NEARBY) {
                            OpenYjtnpTransport(context, name, info, ::found, ::lost, ::pending, { claim(it) }, stopped,
                                playback = { signal, scanned ->
                                    if (token == generation.get() && visible() && !busy()) playback.tryEmit(signal to scanned)
                                }) {
                                if (token == generation.get() && visible() && !busy()) rotations.tryEmit(it)
                            }
                        } else {
                            if (backend == QuickBackend.GOOGLE || googleFallback) {
                                if (!googleAvailable(context)) {
                                    state.value = Discovery(route, warning = context.getString(R.string.play_services_required), retryable = false)
                                    return@launch
                                }
                                QuickShareTransport(context, name, ::found, ::lost, ::pending,
                                    { claim(it) }, { warn(context.getString(R.string.discovery_failed)) }, stopped, local = info)
                            } else {
                                IndependentTransport(context, info, ::found, ::lost, ::pending, { claim(it) },
                                    { if (!tryGoogle()) warn(context.getString(R.string.discovery_failed)) },
                                    { if (!tryGoogle()) stopped() })
                            }
                        }
                        transport = listener
                        startingRadio = listener
                        try {
                            listener.start()
                        } catch (e: Exception) {
                            ensureActive()
                            if (listener is IndependentTransport && tryGoogle()) return@launch
                            throw e
                        }
                        startingRadio = null
                        null
                    }
                    ensureActive()
                    connection = transport
                    if (!visible()) transport.stopAdvertising()
                    state.update { it.copy(local = local, starting = false, ready = true) }
                    if (route != Route.LAN) syncScan()
                } catch (e: Exception) {
                    if (transport !is RadioTransport || token == generation.get()) {
                        transport?.close()
                        if (transport === startingRadio) startingRadio = null
                    }
                    if (isActive && token == generation.get()) {
                        state.value = if (e is java.net.NoRouteToHostException) wifiUnavailable()
                        else Discovery(route, warning = when {
                            e is SecurityException -> context.getString(R.string.nearby_permission_settings)
                            route != Route.LAN -> context.getString(R.string.check_radios)
                            else -> context.getString(R.string.check_wifi)
                        })
                    }
                }
            }
        }
    }

    fun connect(ip: String, port: Int, pin: String? = null, selected: (Peer) -> Unit) {
        val transport = lan.connection as? LanTransport ?: return
        fun stillSelecting() = transport === lan.connection && Route.LAN in searching &&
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
                    it.copy(warning = context.getString(R.string.check_ip))
                }
            }
        }
    }
}
