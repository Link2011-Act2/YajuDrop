package jp.linkserver.yajudrop.transfer.nearby

import android.content.Context
import android.os.ParcelFileDescriptor
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.*
import jp.linkserver.yajudrop.container.*
import jp.linkserver.yajudrop.data.transferSpace
import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.tasks.await
import java.io.File
import java.util.concurrent.atomic.AtomicReference

private const val SERVICE = "jp.linkserver.yajudrop.v1"
private val strategy = Strategy.P2P_POINT_TO_POINT

class NearbyTransport(
    private val context: Context,
    private val alias: String,
    private val found: (Peer) -> Unit,
    private val lost: (String) -> Unit,
    private val offer: (Incoming) -> Boolean,
    private val withdraw: (Incoming) -> Boolean,
    private val shareRadio: Boolean = false,
) : RadioTransport {
    private val client = Nearby.getConnectionsClient(context)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val active = AtomicReference<Link?>()
    @Volatile override var scanning = false
        private set

    private val discovery = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
            if (scanning && info.serviceId == SERVICE) found(Peer(Route.NEARBY, info.endpointName.displayName(), id))
        }
        override fun onEndpointLost(id: String) = lost(id)
    }

    override suspend fun start() {
        client.startAdvertising(alias, SERVICE, lifecycle, AdvertisingOptions.Builder()
            .setStrategy(strategy).setLowPower(shareRadio).build()).await()
    }

    // Advertising remains active while a sender is browsing destinations.
    override suspend fun discover() {
        if (scanning) return
        scanning = true
        try {
            client.startDiscovery(SERVICE, discovery, DiscoveryOptions.Builder()
                .setStrategy(strategy).build()).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            scanning = false
            throw e
        }
    }

    override fun stopDiscovery() {
        if (!scanning) return
        scanning = false
        client.stopDiscovery()
    }

    private val lifecycle = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            val digits = info.authenticationDigits
            if (digits.isNullOrBlank() || !scope.isActive) {
                client.rejectConnection(id)
                if (!info.isIncomingConnection) {
                    active.get()?.takeIf { it.peer.address == id }?.fail(PeerChanged())
                }
                return
            }
            if (info.isIncomingConnection) {
                val link = Link(Peer(Route.NEARBY, info.endpointName.displayName(), id), digits)
                if (!active.compareAndSet(null, link)) {
                    client.rejectConnection(id)
                } else if (!offer(link)) {
                    link.reject()
                } else {
                    scope.launch {
                        delay(75000)
                        if (active.get() === link && link.events == null) link.reject()
                    }
                }
            } else {
                val link = active.get()
                if (link == null || link.peer.address != id) {
                    client.rejectConnection(id)
                } else if (link.peer.alias != info.endpointName.displayName()) {
                    client.rejectConnection(id)
                    link.fail(PeerChanged())
                } else link.invitation.complete(digits)
            }
        }

        override fun onConnectionResult(id: String, resolution: ConnectionResolution) {
            active.get()?.takeIf { it.peer.address == id }?.let {
                if (resolution.status.isSuccess) it.connected.complete(Unit)
                else it.fail(connectionFailure(resolution.status.statusCode))
            }
        }

        override fun onBandwidthChanged(id: String, info: BandwidthInfo) {
            active.get()?.takeIf { it.peer.address == id }?.high = highBandwidth(info.quality)
        }

        override fun onDisconnected(id: String) {
            active.get()?.takeIf { it.peer.address == id }?.fail(TransferStopped())
        }
    }

    override suspend fun send(peer: Peer, payload: Outgoing, events: TransferEvents) {
        val link = Link(peer, null)
        if (!active.compareAndSet(null, link)) throw Busy()
        stopDiscovery()
        try {
            withTimeout(90000) {
                client.requestConnection(alias, peer.address, lifecycle).awaitConnectionRequest()
                val code = link.invitation.await()
                if (!link.confirm(events, code)) {
                    client.rejectConnection(peer.address)
                    throw CancellationException("Device confirmation cancelled")
                }
                link.connect(events)
            }
            link.transmit(payload)
        } finally {
            link.release()
        }
    }

    private inner class Link(override val peer: Peer, override val digits: String?) : Incoming {
        override val names = emptyList<String>()
        override val size: Long? = null
        val invitation = CompletableDeferred<String>()
        val connected = CompletableDeferred<Unit>()
        private val delivered = CompletableDeferred<Unit>()
        private val received = CompletableDeferred<Envelope>()
        private val ack = CompletableDeferred<Unit>()
        private val ackDelivered = CompletableDeferred<Unit>()
        private val pairing = Pairing()
        private val id = peer.address
        @Volatile var events: TransferEvents? = null
        @Volatile var high: Boolean? = null
        @Volatile private var payload: Payload? = null
        @Volatile private var meta: Envelope? = null
        @Volatile private var ackId: Long? = null
        @Volatile private var lastUpdate = System.nanoTime()
        @Volatile private var fileComplete = false
        @Volatile private var available = MAX_CONTENT

        private val callback = object : PayloadCallback() {
            override fun onPayloadReceived(endpoint: String, data: Payload) {
                if (endpoint != id || active.get() !== this@Link) {
                    client.cancelPayload(data.id)
                    data.releaseReceived(context)
                    return
                }
                try {
                    val ready = when (data.type) {
                        Payload.Type.BYTES -> {
                            val bytes = data.asBytes() ?: throw InvalidContainer()
                            if (digits == null) {
                                val outgoing = meta ?: throw InvalidContainer()
                                if (String(bytes, Charsets.UTF_8) != "ok:${outgoing.transfer}") throw InvalidContainer()
                                ack.complete(Unit)
                                return
                            }
                            val envelope = Envelope.parse(bytes)
                            if (data.id == envelope.payload) throw InvalidContainer()
                            if (envelope.size > available) throw NoSpace()
                            val result = pairing.metadata(envelope)
                            meta = envelope
                            events?.preset(envelope.preset)
                            result
                        }
                        Payload.Type.FILE -> {
                            if (digits == null || payload != null) throw InvalidContainer()
                            payload = data
                            pairing.file(data.id)
                        }
                        else -> throw InvalidContainer()
                    }
                    if (ready != null) received.complete(ready)
                } catch (e: Exception) {
                    client.cancelPayload(data.id)
                    // A duplicate FILE or unexpected STREAM is never owned by release().
                    if (payload !== data) data.releaseReceived(context)
                    fail(e)
                }
            }

            override fun onPayloadTransferUpdate(endpoint: String, update: PayloadTransferUpdate) {
                if (endpoint != id || active.get() !== this@Link) return
                val pid = update.payloadId
                if (update.status == PayloadTransferUpdate.Status.FAILURE ||
                    update.status == PayloadTransferUpdate.Status.CANCELED) {
                    fail(TransferStopped())
                    return
                }
                if (pid == ackId && update.status == PayloadTransferUpdate.Status.SUCCESS) ackDelivered.complete(Unit)
                if (pid != payload?.id && pid != meta?.payload) return
                lastUpdate = System.nanoTime()
                val done = update.bytesTransferred
                val total = update.totalBytes
                if (digits != null && (total > available || done > available)) {
                    client.cancelPayload(pid)
                    fail(NoSpace())
                    return
                }
                val expected = meta?.size
                if (expected != null && ((total > 0 && total != expected) || done > expected)) {
                    client.cancelPayload(pid)
                    fail(InvalidContainer())
                    return
                }
                if (total > 0) events?.bytes(done, total, high)
                if (update.status == PayloadTransferUpdate.Status.SUCCESS) {
                    fileComplete = true
                    if (digits == null) delivered.complete(Unit)
                    else try {
                        pairing.completed(pid, done)?.let { received.complete(it) }
                    } catch (e: Exception) { fail(e) }
                }
            }
        }

        // A remote rejection or disconnect can arrive while the sender is still reading the PIN.
        suspend fun confirm(listener: TransferEvents, code: String) = coroutineScope {
            val answer = async { listener.confirm(peer.alias, code) }
            try {
                select {
                    connected.onAwait { throw TransferStopped() } // Success before local consent is invalid.
                    answer.onAwait { it }
                }
            } finally {
                answer.cancel()
            }
        }

        suspend fun connect(listener: TransferEvents) {
            if (active.get() !== this) throw TransferStopped()
            events = listener
            client.acceptConnection(id, callback).await()
            connected.await()
            lastUpdate = System.nanoTime()
        }

        private suspend fun <T> watch(result: Deferred<T>): T {
            while (!result.isCompleted) {
                if (System.nanoTime() - lastUpdate > 90000000000L) throw java.net.SocketTimeoutException()
                withTimeoutOrNull(1500) { result.join() }
            }
            return result.await()
        }

        suspend fun transmit(out: Outgoing) {
            val file = Payload.fromFile(out.file)
            payload = file
            val envelope = Envelope(out.id, file.id, out.file.length(), out.preset)
            meta = envelope
            client.sendPayload(id, Payload.fromBytes(envelope.bytes())).await()
            events!!.bytes(0, envelope.size, high)
            client.sendPayload(id, file).await()
            watch(delivered)
            withTimeout(300000) { ack.await() }
        }

        override suspend fun receive(dir: File, events: TransferEvents): List<WireFile> {
            try {
                stopDiscovery()
                // Nearby's Downloads item and our private copy coexist until the handoff completes.
                available = (dir.transferSpace() / 2).coerceAtMost(MAX_CONTENT)
                if (available == 0L) throw NoSpace()
                withTimeout(90000) { connect(events) }
                val envelope = watch(received)
                events.verifying(0, envelope.size)
                val data = payload!!.asFile() ?: throw InvalidContainer()
                val dest = File(dir, "nearby")
                val job = currentCoroutineContext()
                val input = data.asUri()?.let { context.contentResolver.openInputStream(it) }
                    ?: ParcelFileDescriptor.AutoCloseInputStream(data.asParcelFileDescriptor())
                val size = input.use { source ->
                    dest.outputStream().use { output ->
                        source.pump(envelope.size) { b, n, done ->
                            job.ensureActive()
                            output.write(b, 0, n)
                            events.verifying(done, envelope.size)
                        }
                    }
                }
                if (size != envelope.size || dest.inputStream().use { OpenYjtp.peek(it).preset } != envelope.preset)
                    throw InvalidContainer()
                val response = Payload.fromBytes("ok:${envelope.transfer}".toByteArray())
                ackId = response.id
                client.sendPayload(id, response).await()
                withTimeout(15000) { ackDelivered.await() }
                return listOf(WireFile.Container(dest))
            } finally {
                release()
            }
        }

        fun fail(e: Exception) {
            invitation.completeExceptionally(e)
            connected.completeExceptionally(e)
            delivered.completeExceptionally(e)
            received.completeExceptionally(e)
            ack.completeExceptionally(e)
            ackDelivered.completeExceptionally(e)
            // Once claimed, the transfer pipeline owns release. Otherwise remove the
            // stale prompt immediately so another offer can be presented.
            if (digits != null && events == null && withdraw(this)) release()
        }

        override fun reject() {
            if (active.get() !== this) return
            client.rejectConnection(id)
            fail(Rejected())
            release()
        }

        fun release() {
            if (!active.compareAndSet(this, null)) return
            payload?.let { data ->
                if (!fileComplete) client.cancelPayload(data.id)
                if (digits != null) data.releaseReceived(context) else runCatching { data.close() }
            }
            client.disconnectFromEndpoint(id)
        }
    }

    override fun stopAdvertising() {
        client.stopAdvertising()
        stopDiscovery()
    }

    override fun close() {
        scope.cancel()
        active.get()?.let { it.fail(TransferStopped()); it.release() }
        stopAdvertising()
        client.stopAllEndpoints()
    }
}
