package jp.linkserver.yajudrop.transfer.quickshare.independent

import android.content.Context
import android.net.wifi.WifiManager
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.quickshare.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.EOFException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicLong

internal class NearbyConnection(
    private val context: Context,
    initial: Wire,
    private val localId: String,
    private val local: ByteArray,
) : AutoCloseable {
    @Volatile private var wire = initial
    private lateinit var secure: SecureChannel
    private lateinit var upgrade: Upgrade
    private var remoteId: String? = null
    var remoteTarget = ""
        private set
    private var supportsDirect = false
    private var peer5GHz = false
    private var peerOwnerStation: Int? = null
    private var peerChannels = emptySet<Int>()

    @Suppress("DEPRECATION")
    private fun directMetadata(): ByteArray? {
        if (!context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI_DIRECT)) return null
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return null
        return try {
            if (!wifi.isWifiEnabled) return null
            proto {
                writeBool(1, wifi.is5GHzBandSupported)
                val frequency = wifi.connectionInfo.frequency
                if (frequency > 0) writeInt32(6, frequency)
                val channels = wifi.directChannels(owner = false)
                if (!channels.isNullOrEmpty()) writeByteArray(8, encodeClientChannels(channels))
                writeByteArray(12, proto { writeBool(1, true); writeBool(2, true) })
                writeByteArray(13, byteArrayOf(1)) // packed WIFI_DIRECT_WITH_PASSWORD
            }
        } catch (_: SecurityException) {
            null
        }
    }

    @Volatile private var linkEncryption = false
    private var disconnectVersion = 0
    @Volatile private var paired = false
    private val output = Mutex()
    private val inbox = Channel<Chunk>(8)
    // Ownership passes from the reader to the file consumer through inbox.
    // Recycle only after disk, digest and prefix inspection have all finished.
    private val recycled = java.util.concurrent.ArrayBlockingQueue<ByteArray>(4)
    private val controls = Controls()
    private val disconnected = CompletableDeferred<Unit>()
    private val lastRead = AtomicLong(System.nanoTime())
    private val lastWrite = AtomicLong(0)
    private var interval = 5000L
    @Volatile private var timeout = 30000L
    val pin get() = secure.pin
    val fast get() = wire.medium == Wire.LAN || wire.medium == Wire.DIRECT

    private fun negotiate(client: Boolean): String? {
        val alias = if (client) {
            wire.write(frame(1, proto {
                writeString(1, localId)
                writeByteArray(2, local)
                writeInt32(4, random.nextInt())
                writeEnum(5, wire.medium)
                if (!fast) writeEnum(5, Wire.DIRECT)
                writeByteArray(6, local)
                if (!fast) directMetadata()?.let { writeByteArray(7, it) }
                writeInt32(8, interval.toInt())
                writeInt32(9, timeout.toInt())
            }))
            null
        } else {
            val request = Offline(wire.read(8192)).apply { require(type == 1) }.body
            remoteId = request.string(1).also { require(it.length == 4) }
            supportsDirect = Wire.DIRECT.toLong() in request.numbers(5)
            if (supportsDirect) request.optional(7)?.let { data ->
                val metadata = Fields(data)
                peer5GHz = metadata.int(1, 0) == 1
                peerChannels = metadata.directClientChannels()
                val peerStation = metadata.int(6, -1)
                val owner = metadata.optional(12)?.let { Fields(it).int(1, 0) == 1 } == true
                peerOwnerStation = peerStation.takeIf { owner && peer5GHz && it in 5000..5895 }
                linkTrace { "independent peer supports5=$peer5GHz station=$peerStation owner=$owner cliMHz=$peerChannels" }
            }
            val period = request.number(8, interval)
            val limit = request.number(9, timeout)
            if (period in 1000..10000 && limit in (period * 2)..60000) {
                interval = period
                timeout = limit
            }
            val info = request.optional(6) ?: request.bytes(2)
            remoteTarget = LinkRoles.target(info)
            requireNotNull(Endpoint.name(info))
        }
        linkTrace { "independent request client=$client medium=${wire.medium}" +
            if (client) "" else " peerDirect=$supportsDirect" }
        secure = handshake(wire, client)
        wire.write(frame(2, proto {
            writeInt32(1, 0)
            writeEnum(3, 1)
            writeByteArray(4, proto { writeEnum(1, 1) })
            writeInt32(7, 1) // safe disconnect without auto-resume
        }))
        val response = Offline(wire.read(8192)).apply { require(type == 2) }.body
        if (response.int(3, 0) == 2) throw Rejected()
        require(response.int(1, 0) == 0 && response.int(3, if (response.int(1, -1) == 0) 1 else 0) == 1)
        disconnectVersion = response.int(7, 0)
        linkTrace { "independent secure" }
        return alias
    }

    private fun expired(start: Long, limit: Long) = (System.nanoTime() - start) / 1_000_000 > limit

    suspend fun run(client: Boolean, block: suspend (String?) -> Unit) = coroutineScope {
        val session = currentCoroutineContext().job
        val monitor = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try {
                while (isActive) {
                    delay(1000)
                    val sending = lastWrite.get()
                    if (expired(lastRead.get(), timeout) || sending != 0L && expired(sending, timeout)) {
                        throw SocketTimeoutException()
                    }
                }
            } finally {
                // Tell the receiver to discard its partial file before closing.
                // An unresponsive socket must still unblock the pending writer.
                if (session.isCancelled && paired && !disconnected.isCompleted && !upgrade.switching) {
                    withContext(NonCancellable) {
                        val deadline = launch(Dispatchers.IO) { delay(750); close() }
                        try {
                            runCatching { control(ShareProtocol.cancel()) }
                        } finally {
                            deadline.cancel()
                        }
                    }
                }
                close()
            }
        }
        var reader: Job? = null
        var keepAlive: Job? = null
        try {
            val alias = negotiate(client)
            lastRead.set(System.nanoTime())
            upgrade = Upgrade(context, this, localId, output, ::writeLocked) { next, linkOnly ->
                require(next.medium == Wire.DIRECT)
                linkEncryption = linkOnly
                val prior = wire
                wire = next
                reportLink()
                prior.closeAfterSwitch()
                linkTrace { "independent upgraded medium=${wire.medium} linkEncryption=$linkOnly" }
            }
            reader = launch(Dispatchers.IO) {
                try {
                    var encrypted: ByteArray? = null
                    while (isActive) {
                        val frame = if (linkEncryption) Offline(wire.read()) else {
                            val bytes = wire.read(reuse = encrypted)
                            if (bytes.size >= 8192) encrypted = bytes
                            Offline(secure.open(bytes, if (bytes.size >= 8192) recycled.poll() else null))
                        }
                        lastRead.set(System.nanoTime())
                        when (frame.type) {
                            3 -> when (frame.body.int(1)) {
                                1 -> inbox.send(Chunk(frame.body))
                                2 -> if (frame.body.message(4).int(1) != 3) throw TransferStopped()
                                3 -> Unit
                            }
                            4 -> upgrade.handle(frame.body, client && !fast)
                            5 -> if (!upgrade.switching && frame.body.int(1, 0) == 0) write(frame(5, proto {
                                writeBool(1, true)
                                writeInt64(2, frame.body.number(2, 0))
                            }))
                            6 -> {
                                output.withLock {
                                    if (frame.body.int(1, 0) == 1 && frame.body.int(2, 0) == 0)
                                        writeLocked(disconnect(true))
                                    disconnected.complete(Unit)
                                }
                                break
                            }
                        }
                    }
                    inbox.close(TransferStopped())
                } catch (e: Exception) {
                    inbox.close(e)
                    disconnected.completeExceptionally(e)
                }
            }
            keepAlive = launch(Dispatchers.IO) {
                var sequence = 0
                while (isActive) {
                    delay(interval)
                    if (!disconnected.isCompleted && !upgrade.switching)
                        write(frame(5, proto { writeBool(1, false); writeInt32(2, ++sequence) }))
                }
            }
            withTimeout(20000) {
                control(ShareProtocol.key())
                if (read() != ShareFrame.Key) throw PeerChanged()
                control(ShareProtocol.unpaired())
                if (read() != ShareFrame.Unpaired) throw PeerChanged()
            }
            paired = true
            linkTrace { "independent paired" }
            block(alias)
        } finally {
            keepAlive?.cancel()
            reader?.cancel()
            withContext(NonCancellable) { monitor.cancelAndJoin() }
            if (::upgrade.isInitialized) upgrade.close()
        }
    }

    // Drain only control traffic while the offer is on screen. Never queue
    // early file data for a future approval or leave a withdrawn offer visible.
    suspend fun <T> awaitDecision(decision: Deferred<T>): T {
        while (true) {
            val chunk = select<Chunk?> {
                inbox.onReceive { it }
                decision.onAwait { null }
            } ?: return decision.await()
            val bytes = controls.accept(chunk) ?: continue
            when (ShareProtocol.decode(bytes)) {
                ShareFrame.Response(ShareProtocol.ACCEPT), ShareFrame.Other -> Unit
                else -> throw TransferStopped()
            }
        }
    }

    // After acceptance the sender is busy preparing or writing files. Keep
    // consuming control payloads so a remote cancellation interrupts both.
    suspend fun sendFiles(block: suspend () -> Unit) = coroutineScope {
        val watcher = launch(Dispatchers.IO) {
            while (true) {
                val chunk = inbox.receiveCatching().getOrNull() ?: break
                val bytes = controls.accept(chunk) ?: continue
                if (ShareProtocol.decode(bytes) == ShareFrame.Cancel) throw TransferStopped()
            }
        }
        try {
            block()
            finish(true)
            if (disconnected.isCompleted) watcher.join()
        } finally {
            watcher.cancel()
        }
    }

    @Volatile private var observer: TransferEvents? = null

    @Synchronized private fun reportLink() {
        val events = observer ?: return
        val current = wire
        val medium = when (current.medium) {
            Wire.DIRECT -> TransferMedium.DIRECT
            Wire.LAN -> TransferMedium.LAN
            Wire.BLUETOOTH -> TransferMedium.BLUETOOTH
            Wire.BLE -> TransferMedium.BLE
            else -> return
        }
        events.link(TransferLink(medium, current.frequency, current.ipv6, current.groupOwner))
    }

    // Use only the authenticated connection's actual peer, never an address
    // advertised in metadata. TDLS keeps the TCP stream and SecureMessage intact.
    suspend fun bulk(bytes: Long, events: TransferEvents, transfer: suspend () -> Unit) {
        context.bulkWifiLock(bytes).use {
            val peer = wire.lanPeer?.takeIf {
                bytes >= 8L * 1024 * 1024 && (it.isSiteLocalAddress || it.isLinkLocalAddress)
            }
            val wifi = if (peer == null) null else runCatching {
                context.applicationContext.getSystemService(WifiManager::class.java)
                    ?.takeIf { it.isTdlsSupported && it.isWifiEnabled }
                    ?.also {
                        it.setTdlsEnabled(peer, true)
                        linkTrace { "independent TDLS requested" }
                    }
            }.onFailure { linkTrace { "independent TDLS unavailable" } }.getOrNull()
            try {
                observer = events
                reportLink()
                transfer()
            } finally {
                observer = null
                if (wifi != null && peer != null) runCatching { wifi.setTdlsEnabled(peer, false) }
            }
        }
    }

    suspend fun approved(endpointId: String) = upgrade.approved(endpointId)

    suspend fun hostUpgrade() {
        if (supportsDirect && !fast) upgrade.host(checkNotNull(remoteId), peer5GHz, peerChannels, peerOwnerStation,
            peerNeedsAccept = remoteTarget.isNotEmpty())
    }

    private fun disconnect(ack: Boolean) = frame(6, proto {
        writeBool(1, true)
        writeBool(2, ack)
    })

    suspend fun finish(sending: Boolean) {
        // Either side may request safe disconnect after the final payload.
        // Waiting passively here leaves stock senders waiting for us as well.
        // The remote request can race our last write. Check completion under
        // the same lock as the acknowledgement, without suppressing I/O errors.
        if (disconnectVersion >= 1) output.withLock {
            if (!disconnected.isCompleted) writeLocked(disconnect(false))
        }
        if (sending && disconnectVersion >= 1) {
            withTimeout(30000) { disconnected.await() }
        } else {
            withTimeoutOrNull(5000) {
                try { disconnected.await() } catch (e: EOFException) {
                    if (sending && disconnectVersion != 0) throw e
                }
            }
        }
    }

    private fun writeLocked(bytes: ByteArray) {
        lastWrite.set(System.nanoTime())
        try {
            if (linkEncryption) wire.write(bytes) else secure.seal(bytes, wire::writeFrame)
        } finally {
            lastWrite.set(0)
        }
    }

    suspend fun write(bytes: ByteArray) {
        currentCoroutineContext().ensureActive()
        output.withLock {
            if (disconnected.isCompleted) throw TransferStopped()
            writeLocked(bytes)
        }
    }

    suspend fun control(bytes: ByteArray) {
        val id = random.nextLong()
        write(packet(id, 1, bytes.size.toLong(), 0, bytes, false))
        write(packet(id, 1, bytes.size.toLong(), bytes.size.toLong(), byteArrayOf(), true))
    }

    suspend fun read(files: ReceivingFiles? = null): ShareFrame {
        while (true) {
            val chunk = withTimeout(files?.idleLimitMs ?: TRANSFER_IDLE_MS) { inbox.receive() }
            if (files != null && files.owns(chunk.id)) {
                files.accept(chunk, fast)
                if (!linkEncryption && chunk.bytes.size >= 8192) recycled.offer(chunk.bytes.buffer)
                return ShareFrame.Other
            }
            val bytes = controls.accept(chunk) ?: continue
            when (val decoded = ShareProtocol.decode(bytes, context.getString(jp.linkserver.yajudrop.R.string.message))) {
                ShareFrame.Cancel -> throw TransferStopped()
                ShareFrame.Other -> continue
                else -> return decoded
            }
        }
    }

    override fun close() = wire.close()
}
