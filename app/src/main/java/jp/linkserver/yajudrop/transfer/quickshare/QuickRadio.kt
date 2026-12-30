package jp.linkserver.yajudrop.transfer.quickshare

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.RemoteException
import android.os.SystemClock
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.*
import jp.linkserver.yajudrop.data.Storage
import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.tasks.await
import java.util.UUID

internal class QuickRadio(
    private val context: Context,
    private val local: ByteArray,
    private val events: IQuickEvents,
    private val direct: Boolean,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val client = Nearby.getConnectionsClient(context)
    private val serviceId = if (direct) context.packageName else Endpoint.SERVICE
    private val strategy = Strategy.P2P_POINT_TO_POINT
    private val workspace = Storage(context).work
    private var advertising = false
    private var scan: EndpointDiscoveryCallback? = null
    private var discoveryJob: Job? = null
    private var active: ShareSession? = null
    private val clients = mutableMapOf<String, ByteArray>()
    private val bulkTargets = mutableMapOf<String, String>()
    private val lastSeen = mutableMapOf<String, Long>()
    private var expectedCallback: ByteArray? = null
    private var lookup: Job? = null
    private var nextLookup = 0L
    private val invitations = FastInitiation(context, local, direct, ::findSender) {
        // Only the public registration competes with the system receiver.
        // Restarting the private one invalidates endpoints already visible to a sender.
        if (!direct) scope.launch {
            // Android may change the system service's advertising mode on fast initiation.
            // Re-announce our public endpoint once, after that transition has settled.
            delay(2_800)
            if (advertising && active == null && lookup?.isActive != true) {
                client.stopAdvertising()
                advertise()
            }
        }
    }

    fun start() {
        advertising = true
        advertise()
    }

    private fun advertise() {
        scope.launch {
            try {
                val options = AdvertisingOptions.Builder().setStrategy(strategy)
                    .setConnectionType(ConnectionType.DISRUPTIVE).setLowPower(false).build()
                // The system receiver may still be releasing the same service.
                // Retry only initial registration, never a live link or a refresh.
                var retries = 0
                while (advertising) {
                    try {
                        val info = if (direct && DirectLink.capability(context) != null)
                            LinkRoles.bulkAdvertisement(local) else local
                        client.startAdvertising(info, serviceId, lifecycle, options).await()
                        break
                    } catch (e: ApiException) {
                        if (listening || active != null || retries == 2) throw e
                        delay(if (retries++ == 0) 1_000L else 3_000L)
                    }
                }
                if (advertising) {
                    if (!listening) {
                        listening = true
                        invitations.start()
                    }
                    notify { started() }
                }
            } catch (e: Exception) {
                if (isActive && advertising) notify { unavailable() }
            }
        }
    }

    private var listening = false

    fun discover(enabled: Boolean, signal: Boolean = false) {
        if (!enabled) {
            invitations.stopSignal()
            discoveryJob?.cancel()
            discoveryJob = null
            if (scan != null) {
                scan = null
                client.stopDiscovery()
            }
            return
        }
        if (scan != null) return
        lookup?.cancel()
        clients.clear()
        bulkTargets.clear()
        lastSeen.clear()
        discoveryJob = scope.launch {
            // A stock wake-up can restart the peer's public Bluetooth listener
            // while our private connection is being established. Give already
            // visible YajuDrop peers the first discovery window.
            if (signal && !direct) invitations.signal()
            val options = DiscoveryOptions.Builder().setStrategy(strategy).setLowPower(false).build()
            // Play services can report success while the stock app still owns the BLE
            // discovery slot. Refresh a silent search once. Never interrupt a visible
            // result, a connection attempt, or the independent receiving advertisement.
            repeat(2) { attempt ->
                val callback = Search()
                scan = callback
                try {
                    withTimeout(15_000) { client.startDiscovery(serviceId, callback, options).await() }
                    linkTrace { "discovery started private=$direct" }
                } catch (e: Exception) {
                    if (!isActive || scan !== callback) return@launch
                    scan = null
                    invitations.stopSignal()
                    client.stopDiscovery()
                    notify { discoveryFailed() }
                    return@launch
                }
                if (attempt != 0 || callback.foundPeer) return@launch
                if (signal && direct) {
                    delay(1_500)
                    if (scan !== callback || callback.foundPeer || active != null) return@launch
                    invitations.signal()
                    delay(8_500)
                } else delay(10_000)
                if (scan !== callback || callback.foundPeer || active != null) return@launch
                scan = null
                client.stopDiscovery()
            }
        }
    }

    private inner class Search : EndpointDiscoveryCallback() {
        var foundPeer = false
            private set

        override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
            if (scan !== this || info.serviceId != serviceId) return
            if (LinkRoles.isCallback(info.endpointInfo) || (direct && LinkRoles.target(info.endpointInfo).isEmpty())) return onEndpointLost(id)
            val name = Endpoint.name(info.endpointInfo) ?: return onEndpointLost(id)
            if (LinkRoles.isClient(info.endpointInfo)) clients[id] = info.endpointInfo
            else clients.remove(id)
            if (direct && LinkRoles.supportsBulk(info.endpointInfo)) {
                bulkTargets[id] = LinkRoles.target(info.endpointInfo)
            } else bulkTargets.remove(id)
            if (direct) lastSeen[id] = SystemClock.elapsedRealtime()
            foundPeer = true
            linkTrace { "discovery found private=$direct bulk=${id in bulkTargets}" }
            notify { found(id, name, LinkRoles.target(info.endpointInfo)) }
        }

        override fun onEndpointLost(id: String) {
            if (scan === this) {
                clients.remove(id)
                bulkTargets.remove(id)
                lastSeen.remove(id)
                notify { lost(id) }
            }
        }
    }

    // Some older phones run a second AP alongside their existing Wi-Fi connection.
    // For a large direct send let the disconnected, newer phone advertise the link.
    // Do not change which user sends the introduction or approves the file.
    private fun findSender(sender: ByteArray) {
        val now = SystemClock.elapsedRealtime()
        if (!advertising || active != null || scan != null || lookup?.isActive == true || now < nextLookup) return
        nextLookup = now + 12_000
        lookup = scope.launch {
            val match = CompletableDeferred<Pair<String, ByteArray>>()
            val callback = object : EndpointDiscoveryCallback() {
                override fun onEndpointLost(id: String) {}
                override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
                    if (info.serviceId == serviceId && LinkRoles.matches(info.endpointInfo, sender)) {
                        match.complete(id to info.endpointInfo)
                    }
                }
            }
            val (id, remote) = try {
                withTimeoutOrNull(4_500) {
                    val options = DiscoveryOptions.Builder().setStrategy(strategy).setLowPower(false).build()
                    client.startDiscovery(serviceId, callback, options).await()
                    match.await()
                }
            } catch (_: ApiException) {
                null
            } catch (_: SecurityException) {
                null
            } finally {
                client.stopDiscovery()
            } ?: return@launch
            if (!advertising || active != null || scan != null) return@launch
            val name = Endpoint.name(remote) ?: return@launch
            val incoming = ShareSession(context, client, UUID.randomUUID().leastSignificantBits,
                id, name, workspace, events)
            lookup = null
            incoming.expectedTarget = LinkRoles.target(remote)
            runSession(incoming) {
                val pin = withTimeout(8_000) {
                    request(LinkRoles.callback(local), id, ConnectionType.DISRUPTIVE)
                    invited.await()
                }
                receive(pin)
            }
        }
    }

    private suspend fun request(info: ByteArray, id: String, mode: Int, controlOnly: Boolean = false) {
        val options = ConnectionOptions.Builder().setConnectionType(mode).setLowPower(controlOnly).build()
        linkTrace { "request start private=$direct controlOnly=$controlOnly" }
        client.requestConnection(info, id, lifecycle, options).awaitConnectionRequest()
        linkTrace { "request submitted" }
    }

    // Discovery is stopped while encoding. A selected endpoint may already have
    // expired. Match the full salted advertisement, never a device name alone.
    private suspend fun ShareSession.refreshTarget(target: String, requireBulk: Boolean) {
        check(direct && target.isNotEmpty() && !invited.isCompleted)
        val result = CompletableDeferred<String>()
        val callback = object : EndpointDiscoveryCallback() {
            override fun onEndpointLost(id: String) = Unit
            override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
                if (info.serviceId == serviceId && LinkRoles.accepts(target, info.endpointInfo) &&
                    (!requireBulk || LinkRoles.supportsBulk(info.endpointInfo))) result.complete(id)
            }
        }
        linkTrace { "discovery recheck" }
        try {
            val match = withTimeout(2_500) {
                val options = DiscoveryOptions.Builder().setStrategy(strategy).setLowPower(false).build()
                client.startDiscovery(serviceId, callback, options).await()
                result.await()
            }
            linkTrace { "discovery verified changed=${endpoint != match}" }
            selectEndpoint(match)
        } finally {
            client.stopDiscovery()
        }
    }

    private fun notify(block: IQuickEvents.() -> Unit) {
        if (!scope.isActive) return
        try {
            events.block()
        } catch (_: RemoteException) {
            close()
        }
    }

    private val lifecycle = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            if (!scope.isActive) return
            linkTrace { "request initiated incoming=${info.isIncomingConnection}" }
            val session = active
            val name = Endpoint.name(info.endpointInfo)
            val token = info.rawAuthenticationToken
            if (token.isEmpty() || name == null) {
                client.rejectConnection(id)
                if (id == session?.endpoint && !info.isIncomingConnection) session.abort(PeerChanged())
                return
            }
            val pin = Endpoint.pin(token)
            if (info.isIncomingConnection) {
                if (LinkRoles.isCallback(info.endpointInfo)) {
                    if (session != null && session.alias == name && !session.invited.isCompleted &&
                        info.endpointInfo.contentEquals(expectedCallback)) {
                        session.acceptCallback(id, pin)
                    } else client.rejectConnection(id)
                    return
                }
                if (session != null || !advertising || (direct && LinkRoles.target(info.endpointInfo).isEmpty())) {
                    client.rejectConnection(id)
                    return
                }
                val incoming = ShareSession(context, client, UUID.randomUUID().leastSignificantBits,
                    id, name, workspace, events, direct)
                runSession(incoming) { receive(pin) }
            } else if (session != null && session.endpoint == id && session.alias == name &&
                session.expectedTarget?.let { LinkRoles.accepts(it, info.endpointInfo) } == true) {
                session.invited.complete(pin)
            } else {
                client.rejectConnection(id)
                if (session?.endpoint == id) session.abort(PeerChanged())
            }
        }

        override fun onConnectionResult(id: String, result: ConnectionResolution) {
            active?.takeIf { it.endpoint == id }?.let {
                linkTrace { "request result status=${result.status.statusCode}" }
                if (result.status.isSuccess) it.connected.complete(Unit)
                else it.abort(connectionFailure(result.status.statusCode))
            }
        }

        override fun onBandwidthChanged(id: String, info: BandwidthInfo) {
            active?.takeIf { it.endpoint == id }?.quality = info.quality
        }

        override fun onDisconnected(id: String) {
            active?.takeIf { it.endpoint == id }?.disconnected()
        }
    }

    private fun runSession(session: ShareSession, trial: Boolean = false, operation: suspend ShareSession.() -> Unit) {
        lookup?.cancel()
        active = session
        scope.launch {
            var error: Exception? = null
            try {
                session.execute(operation)
            } catch (e: Exception) {
                error = e
                linkTrace { "session failed type=${e.javaClass.simpleName} status=${(e.cause as? ApiException)?.statusCode}" }
            } finally {
                session.release()
                if (active === session) active = null
            }
            if (error == null) notify { completed(session.token) }
            else {
                val cause = QuickFailure.from(error)
                val reason = if (trial && !session.offerStarted &&
                    (cause == QuickFailure.STOPPED || cause == QuickFailure.TIMEOUT)) QuickFailure.UNAVAILABLE else cause
                notify { failed(session.token, reason.ordinal) }
            }
        }
    }

    private suspend fun ShareSession.tryCallback(peer: ByteArray, size: Long) {
        if (!advertising || Endpoint.name(peer) != alias) return
        val cm = this@QuickRadio.context.getSystemService(ConnectivityManager::class.java)
        val wifi = cm?.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val hint = LinkRoles.invite(local, peer, size, wifi) ?: return
        val unavailable = CompletableDeferred<Unit>()
        expectedCallback = LinkRoles.callback(peer)
        try {
            invitations.stopSignal()
            invitations.signal(hint) { unavailable.complete(Unit) }
            withTimeoutOrNull(8_000) {
                select<Unit> {
                    invited.onAwait { }
                    unavailable.onAwait { }
                }
            }
        } finally {
            expectedCallback = null
            invitations.stopSignal()
        }
    }

    fun send(token: Long, endpoint: String, alias: String, target: String, directory: String, name: String, size: Long, trial: Boolean,
        names: Array<String>, types: Array<String>, message: Boolean) {
        if (active != null) {
            notify { failed(token, QuickFailure.BUSY.ordinal) }
            return
        }
        val outgoing = ShareSession(context, client, token, endpoint, alias, workspace, events, direct)
        outgoing.expectedTarget = target
        runSession(outgoing, trial) {
            if (trial) {
                check(direct && target.isNotEmpty())
                withTimeout(6_000) { request(local, endpoint, ConnectionType.NON_DISRUPTIVE) }
                send(directory, name, size, trial = true)
                return@runSession
            }
            // As in Google's sender, prefer high bandwidth for files over 1 MB.
            // Let Play services manage the normal FILE route for stock, older or
            // unconfirmed peers. Otherwise reserve Wi-Fi for post-PIN group setup.
            val controlOnly = direct && size >= DirectLink.MIN_SIZE && bulkTargets[endpoint] == target &&
                DirectLink.capability(context) != null
            val mode = when {
                controlOnly -> ConnectionType.NON_DISRUPTIVE
                size > 1_000_000 -> ConnectionType.DISRUPTIVE
                else -> ConnectionType.BALANCED
            }
            clients[endpoint]?.let {
                if (!LinkRoles.accepts(target, it)) throw PeerChanged()
                tryCallback(it, size)
            }
            val recheck = direct && target.isNotEmpty() && clients[endpoint] == null
            if (!invited.isCompleted) withTimeout(if (recheck) 10_000L else 60_000L) {
                val seen = lastSeen[endpoint]
                if (recheck && (seen == null || SystemClock.elapsedRealtime() - seen >= 35_000)) {
                    refreshTarget(target, controlOnly)
                }
                try {
                    request(local, outgoing.endpoint, mode, controlOnly)
                } catch (e: TransferStopped) {
                    val status = (e.cause as? ApiException)?.statusCode
                    if (!recheck || invited.isCompleted || !canRetryRequest(status)) throw e
                    linkTrace { "request retry status=$status" }
                    refreshTarget(target, controlOnly)
                    request(local, outgoing.endpoint, mode, controlOnly)
                }
                // A submitted request is not a connection. Never issue another
                // request after submission, even if its callback is late.
                if (recheck) invited.await()
            }
            send(directory, name, size, allowDirect = controlOnly, names = names, types = types, message = message)
        }
    }

    fun proceed(token: Long) {
        active?.takeIf { it.token == token }?.selected?.complete(Unit)
    }

    fun answer(token: Long, allow: Boolean, directory: String) {
        active?.takeIf { it.token == token }?.decision?.complete(if (allow) directory else null)
    }

    fun cancel(token: Long) {
        active?.takeIf { it.token == token }?.abort(TransferStopped(), cancel = true)
    }

    fun stopAdvertising() {
        lookup?.cancel()
        invitations.stop()
        discover(false)
        if (advertising) {
            advertising = false
            client.stopAdvertising()
        }
    }

    fun close() {
        if (!scope.isActive) return
        stopAdvertising()
        scope.cancel()
        active?.release()
        active = null
        client.stopAllEndpoints()
    }
}
