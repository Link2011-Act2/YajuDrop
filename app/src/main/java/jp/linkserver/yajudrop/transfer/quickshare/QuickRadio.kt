package jp.linkserver.yajudrop.transfer.quickshare

import android.content.Context
import android.os.RemoteException
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.*
import jp.linkserver.yajudrop.data.Storage
import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.*
import kotlinx.coroutines.tasks.await
import java.util.UUID

/** Owns only the NearbySharing namespace, never YajuDrop's separate Nearby endpoints. */
internal class QuickRadio(
    private val context: Context,
    alias: String,
    private val events: IQuickEvents,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val client = Nearby.getConnectionsClient(context)
    private val local = Endpoint.encode(alias)
    private val strategy = Strategy.P2P_POINT_TO_POINT
    private val workspace = Storage(context).work
    private var advertising = false
    private var scan: EndpointDiscoveryCallback? = null
    private var discoveryJob: Job? = null
    private var active: ShareSession? = null
    private val invitations = FastInitiation(context) {
        scope.launch {
            // Android may change the system service's advertising mode on fast initiation.
            // Re-announce our public endpoint once, after that transition has settled.
            delay(2_800)
            if (advertising && active == null) {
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
                client.startAdvertising(local, Endpoint.SERVICE, lifecycle, options).await()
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

    fun discover(enabled: Boolean) {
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
        discoveryJob = scope.launch {
            invitations.signal()
            val options = DiscoveryOptions.Builder().setStrategy(strategy).setLowPower(false).build()
            // Play services can report success while the stock app still owns the BLE
            // discovery slot. Refresh a silent search once. Never interrupt a visible
            // result, a connection attempt, or the independent receiving advertisement.
            repeat(2) { attempt ->
                val callback = Search()
                scan = callback
                try {
                    withTimeout(15_000) { client.startDiscovery(Endpoint.SERVICE, callback, options).await() }
                } catch (e: Exception) {
                    if (!isActive || scan !== callback) return@launch
                    scan = null
                    invitations.stopSignal()
                    client.stopDiscovery()
                    notify { discoveryFailed() }
                    return@launch
                }
                if (attempt != 0 || callback.foundPeer) return@launch
                delay(10_000)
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
            if (scan !== this || info.serviceId != Endpoint.SERVICE) return
            val name = Endpoint.name(info.endpointInfo) ?: return
            foundPeer = true
            notify { found(id, name) }
        }

        override fun onEndpointLost(id: String) {
            if (scan === this) notify { lost(id) }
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
                if (session != null || !advertising) {
                    client.rejectConnection(id)
                    return
                }
                val incoming = ShareSession(context, client, UUID.randomUUID().leastSignificantBits,
                    id, name, workspace, events)
                runSession(incoming) { receive(pin) }
            } else if (session != null && session.endpoint == id && session.alias == name) {
                session.invited.complete(pin)
            } else {
                client.rejectConnection(id)
                if (session?.endpoint == id) session.abort(PeerChanged())
            }
        }

        override fun onConnectionResult(id: String, result: ConnectionResolution) {
            active?.takeIf { it.endpoint == id }?.let {
                if (result.status.isSuccess) it.connected.complete(Unit)
                else it.abort(if (result.status.statusCode == ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED)
                    Rejected() else TransferStopped())
            }
        }

        override fun onBandwidthChanged(id: String, info: BandwidthInfo) {
            active?.takeIf { it.endpoint == id }?.quality = info.quality
        }

        override fun onDisconnected(id: String) {
            active?.takeIf { it.endpoint == id }?.disconnected()
        }
    }

    private fun runSession(session: ShareSession, operation: suspend ShareSession.() -> Unit) {
        active = session
        scope.launch {
            var error: Exception? = null
            try {
                session.execute(operation)
            } catch (e: Exception) {
                error = e
            } finally {
                session.release()
                if (active === session) active = null
            }
            if (error != null) notify { failed(session.token, QuickFailure.from(error).ordinal) }
            else notify { completed(session.token) }
        }
    }

    fun send(token: Long, endpoint: String, alias: String, directory: String, name: String) {
        if (active != null) {
            notify { failed(token, QuickFailure.BUSY.ordinal) }
            return
        }
        val outgoing = ShareSession(context, client, token, endpoint, alias, workspace, events)
        runSession(outgoing) {
            // As in Google's sender, prefer high bandwidth for files over 1 MB.
            val size = withContext(Dispatchers.IO) { java.io.File(workspace.quickDirectory(directory), "encoded.png").length() }
            val mode = if (size > 1_000_000) ConnectionType.DISRUPTIVE else ConnectionType.BALANCED
            val options = ConnectionOptions.Builder().setConnectionType(mode)
                .setLowPower(false).build()
            withTimeout(60_000) { client.requestConnection(local, endpoint, lifecycle, options).await() }
            send(directory, name)
        }
    }

    fun answer(token: Long, allow: Boolean, directory: String) {
        active?.takeIf { it.token == token }?.decision?.complete(if (allow) directory else null)
    }

    fun cancel(token: Long) {
        active?.takeIf { it.token == token }?.abort(TransferStopped(), cancel = true)
    }

    fun stopAdvertising() {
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
