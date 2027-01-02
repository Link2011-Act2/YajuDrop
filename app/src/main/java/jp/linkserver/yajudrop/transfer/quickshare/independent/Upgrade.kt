package jp.linkserver.yajudrop.transfer.quickshare.independent

import android.content.Context
import android.net.wifi.WifiAvailableChannel
import android.net.wifi.WifiManager
import android.os.Build
import jp.linkserver.yajudrop.transfer.TransferStopped
import jp.linkserver.yajudrop.transfer.quickshare.DirectChannels
import jp.linkserver.yajudrop.transfer.quickshare.DirectGroup
import jp.linkserver.yajudrop.transfer.quickshare.DirectOffer
import jp.linkserver.yajudrop.transfer.quickshare.linkTrace
import jp.linkserver.yajudrop.transfer.quickshare.withDirectGroup
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.net.Inet6Address
import java.net.Socket
import java.util.UUID

// null means try the peer or 2.4 GHz, zero delegates 5 GHz selection to Android.
// A station connection alone does not imply we can host on that channel.
internal fun ownerFrequency(station: Int, usable: Set<Int>?, peer: Set<Int>, peerStation: Int? = null): Int? {
    // Same-channel concurrency can work even when GO channels are empty
    // and an automatic 5 GHz group fails. Android still authorizes the request.
    fun compatible(mhz: Int) = DirectChannels.fast5GHz(mhz) && (peer.isEmpty() || mhz in peer)
    if (compatible(station)) return station
    if (peerStation != null && compatible(peerStation)) return peerStation
    usable?.filter(::compatible)?.minOrNull()?.let { return it }
    // Some peers omit their active AP channel from the P2P client list.
    // Only probe that specific, locally supported channel as a last 5 GHz option.
    if (peerStation != null && DirectChannels.fast5GHz(peerStation)) return peerStation
    // Delegate to Android only when channel reporting itself is unavailable.
    if (usable == null) return if (station in 5000..5895 || peer.isNotEmpty() && peer.none(::compatible)) null else 0
    return null
}

internal fun canOffer5GHz(actual: Int, preferred: Int?, peer: Set<Int>) =
    DirectChannels.fast5GHz(actual) && (peer.isEmpty() || actual in peer || actual == preferred)

// MediumMetadata.wifi_direct_cli_usable_channels is advisory. Both the
// initial connection and an incoming role change can carry it.
internal fun Fields.directClientChannels(): Set<Int> = runCatching {
    optional(8)?.let { Fields(it).repeatedInts(1) }.orEmpty()
        .filter { it in 2412..2484 || it in 5000..5895 }.toSet()
}.getOrDefault(emptySet())

internal fun encodeClientChannels(channels: Set<Int>) = proto {
    writeByteArray(1, proto { channels.forEach { writeInt32NoTag(it) } })
}

internal fun WifiManager.directChannels(owner: Boolean): Set<Int>? {
    if (Build.VERSION.SDK_INT < 34) return null
    return try {
        // WIFI_BAND_5_GHZ_WITH_DFS, as required by getUsableChannels.
        if (owner) {
            getUsableChannels(6, WifiAvailableChannel.OP_MODE_WIFI_DIRECT_GO)
                .map { it.frequencyMhz }.filter { it in 5000..5895 }.toSet()
        } else {
            // Report both supported bands to the peer, including the 2.4 GHz fallback.
            listOf(1, 6).flatMap { getUsableChannels(it, WifiAvailableChannel.OP_MODE_WIFI_DIRECT_CLI) }
                .map { it.frequencyMhz }.toSet()
        }
    } catch (_: SecurityException) {
        null // The nearby-device permission may have been revoked.
    } catch (_: UnsupportedOperationException) {
        null // Channel reporting is optional on older Wi-Fi firmware.
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal fun directPathRequest(channels: Set<Int>) = proto {
    writeEnum(1, Wire.DIRECT)
    writeByteArray(10, proto {
        writeByteArray(1, byteArrayOf(Wire.DIRECT.toByte()))
        writeByteArray(2, proto {
            writeBool(1, true)
            if (channels.isNotEmpty()) writeByteArray(8, encodeClientChannels(channels))
            writeByteArray(12, proto { writeBool(2, true) })
        })
    })
}

// A role request precedes ACCEPT on the same channel. The receiver can
// then send ACCEPT, and the sender can host before starting file traffic.
internal class UpgradeApproval {
    val ready = CompletableDeferred<Unit>()
    val roleChange = CompletableDeferred<Unit>()
    val approvedPeer = CompletableDeferred<String>()

    suspend fun awaitAccept(peerNeedsAccept: Boolean) = withTimeout(30_000) {
        select {
            ready.onAwait { }
            if (peerNeedsAccept) roleChange.onAwait { }
        }
    }

    suspend fun approved(endpointId: String) {
        approvedPeer.complete(endpointId)
        if (roleChange.isCompleted) withTimeout(30_000) { ready.await() }
    }
}

/** Nearby BWU. Negotiate the new medium on the existing authenticated channel. */
internal class Upgrade(
    private val context: Context,
    private val scope: CoroutineScope,
    private val localId: String,
    private val output: Mutex,
    private val send: (ByteArray) -> Unit,
    private val replace: (Wire, Boolean) -> Unit,
) {
    private val last = CompletableDeferred<Unit>()
    private val safe = CompletableDeferred<Unit>()
    private val approval = UpgradeApproval()

    suspend fun approved(endpointId: String) = approval.approved(endpointId)

    @Volatile private var group: Job? = null
    @Volatile private var requestedPath: CompletableDeferred<Fields?>? = null
    @Volatile var switching = false
        private set

    private fun event(type: Int, path: ByteArray? = null, endpoint: String? = null,
        linkEncryption: Boolean = false) = frame(4, proto {
        writeEnum(1, type)
        if (path != null) writeByteArray(2, path)
        if (endpoint != null) writeByteArray(3, proto {
            writeString(1, endpoint)
            writeBool(2, linkEncryption)
        })
        if (type == 6) writeByteArray(4, byteArrayOf())
    })

    suspend fun handle(body: Fields, canJoin: Boolean) {
        when (val type = body.int(1)) {
            1 -> {
                val path = body.message(2)
                val medium = path.int(1)
                if (medium == Wire.DIRECT && requestedPath?.complete(path) == true) return
                if (canJoin && medium == Wire.DIRECT && group == null) start(false) { join(path) }
                else output.withLock { send(event(5, proto { writeEnum(1, medium) })) }
            }
            2 -> { require(group != null); last.complete(Unit) }
            3 -> {
                require(last.isCompleted)
                safe.complete(Unit)
                withTimeout(10000) { approval.ready.await() }
            }
            5 -> if (!switching) {
                if (requestedPath?.complete(null) == true) return
                group?.cancel()
                approval.ready.complete(Unit)
            }
            7 -> {
                val path = body.message(2)
                val request = path.message(10)
                val metadata = request.optional(2)?.let { Fields(it) }
                val media = request.repeatedInts(1)
                val direct = Wire.DIRECT in media
                val client = metadata?.optional(12)?.let { Fields(it).int(2, 0) == 1 }
                linkTrace { "independent host request media=$media client=$client" }
                if (canJoin && group == null && direct && client != false) {
                    approval.roleChange.complete(Unit)
                    startHost(null, metadata?.int(1, 0) == 1, metadata?.directClientChannels().orEmpty(), null)
                } else output.withLock { send(event(5, proto { writeEnum(1, path.int(1, 0)) })) }
            }
            else -> linkTrace { "independent upgrade event=$type" }
        }
    }

    private suspend fun switch(socket: Socket, group: DirectGroup, linkEncryption: Boolean = false, introduction: (Wire) -> Unit) {
        socket.soTimeout = 6000
        val next = Wire(socket, group)
        introduction(next)
        socket.soTimeout = 0
        output.withLock {
            switching = true
            send(event(2))
            withTimeout(10000) { last.await() }
            send(event(3))
            withTimeout(10000) { safe.await() }
            replace(next, linkEncryption)
            switching = false
            approval.ready.complete(Unit)
        }
        awaitCancellation() // own the group and its socket for the rest of the transfer
    }

    private fun start(initiatedLocally: Boolean, block: suspend () -> Unit) {
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                block()
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (switching || last.isCompleted) throw TransferStopped()
                linkTrace { "independent upgrade failed local=$initiatedLocally type=${e.javaClass.simpleName}" }
                if (!initiatedLocally) output.withLock { send(event(5, proto { writeEnum(1, Wire.DIRECT) })) }
                approval.ready.complete(Unit)
            }
        }
        group = job
        job.start()
    }

    // Nearby UPGRADE_PATH_REQUEST. Let a peer with a 5 GHz station try
    // hosting when our driver cannot. No credentials have been offered yet.
    private suspend fun requestOwner(): Fields? {
        val reply = CompletableDeferred<Fields?>()
        requestedPath = reply
        return try {
            val channels = context.applicationContext.getSystemService(WifiManager::class.java)
                ?.directChannels(owner = false).orEmpty()
            output.withLock { send(event(7, directPathRequest(channels))) }
            // A YajuDrop sender needs ACCEPT before hosting. Stock starts
            // hosting directly and would send the file over BLE on ACCEPT.
            approval.roleChange.complete(Unit)
            withTimeoutOrNull(3000) { reply.join() }
            reply.complete(null)
            reply.await()
        } finally {
            requestedPath = null
        }
    }

    suspend fun host(remoteId: String, peer5GHz: Boolean, peerChannels: Set<Int>, peerOwnerStation: Int?,
        peerNeedsAccept: Boolean) {
        startHost(remoteId, peer5GHz, peerChannels, peerOwnerStation)
        approval.awaitAccept(peerNeedsAccept)
    }

    @Suppress("DEPRECATION")
    private fun startHost(initiator: String?, peer5GHz: Boolean, peerChannels: Set<Int>, peerOwnerStation: Int?) {
        val name = "DIRECT-" + UUID.randomUUID().toString().replace("-", "").take(16)
        val password = DirectOffer.secret()
        start(initiator != null) {
            // A request can arrive on the reader just before ACCEPT is consumed.
            // Do not block that reader or create a group until both sides agreed.
            val remoteId = initiator ?: approval.approvedPeer.await()
            var opportunistic = false
            val preferred = if (!peer5GHz) null else runCatching {
                context.applicationContext.getSystemService(WifiManager::class.java)
                    ?.takeIf { it.is5GHzBandSupported }
                    ?.let { wifi ->
                        val channels = wifi.directChannels(owner = true)
                        linkTrace { "independent GO usableMHz=$channels" }
                        val sharedStation = peerOwnerStation?.takeIf {
                            it in channels.orEmpty() || it in wifi.directChannels(owner = false).orEmpty()
                        }
                        val selected = ownerFrequency(wifi.connectionInfo.frequency, channels, peerChannels, sharedStation)
                        if (selected != null && selected > 0) {
                            val unlisted = peerChannels.isNotEmpty() && selected !in peerChannels
                            if (unlisted) linkTrace { "independent probe unlisted peer station MHz=$selected" }
                            opportunistic = unlisted || channels?.contains(selected) == false
                        }
                        selected
                    }
            }.getOrNull()
            var offered = false
            suspend fun create(fallback: Boolean) = context.withDirectGroup(
                name, password, host = true, frequency = if (fallback) 0 else preferred ?: 0,
                fallback = fallback, opportunistic = !fallback && opportunistic, retryBand = !opportunistic,
            ) { link ->
                // Android may choose a different channel after a fixed request
                // was rejected. Check the actual group before sending credentials.
                if (!fallback && !canOffer5GHz(link.frequency, preferred, peerChannels)) {
                    throw IOException("No common Wi-Fi Direct channel")
                }
                withDirectClient(link.local, offer = { port, ipv6 ->
                    val offer = proto {
                        writeEnum(1, Wire.DIRECT)
                        writeByteArray(6, proto {
                            writeString(1, name)
                            writeString(2, password)
                            writeInt32(3, port)
                            writeInt32(4, link.frequency)
                            writeString(5, link.owner.hostAddress)
                            if (ipv6 != null) writeByteArray(6, ipv6.address)
                        })
                        writeBool(7, false)
                        writeBool(9, true)
                    }
                    output.withLock {
                        offered = true
                        send(event(1, offer))
                    }
                }) { socket ->
                    currentCoroutineContext().ensureActive()
                    linkTrace { "independent Direct accepted ipv6=${socket.localAddress is Inet6Address}" }
                    switch(socket, link) { next ->
                        val hello = Offline(next.read(8192))
                        require(hello.type == 4 && hello.body.int(1) == 4)
                        require(hello.body.message(3).string(1) == remoteId)
                        next.write(event(6))
                    }
                }
            }
            if (preferred != null) {
                try {
                    create(fallback = false)
                    return@start
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    // Never send a second offer after the peer may have started joining.
                    if (offered || e !is IOException && e !is TimeoutCancellationException) throw e
                }
            }
            // An empty local GO list is also a reason to try the peer's 5 GHz
            // station. Never request another role change in response to one.
            val reverse = if (peerOwnerStation != null) requestOwner() else null
            if (reverse != null) {
                linkTrace { "independent peer hosting after role switch" }
                try {
                    join(reverse)
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (!switching && !last.isCompleted) output.withLock {
                        send(event(5, proto { writeEnum(1, Wire.DIRECT) }))
                    }
                    throw failure
                }
                return@start
            }
            linkTrace { "independent use 2.4 GHz" }
            create(fallback = true)
        }
    }

    private suspend fun join(path: Fields) {
        val credentials = path.message(6)
        val name = credentials.string(1)
        val password = credentials.string(2)
        val port = credentials.int(3)
        require(name.startsWith("DIRECT-") && name.toByteArray().size in 9..32)
        require(password.length in 8..63 && port in 1..65535)
        // P2P_POINT_TO_POINT can use the group's WPA-protected link for the data
        // channel. Only honor an authenticated Direct offer, never guess the
        // framing from incoming bytes or retry a failed MAC in another mode.
        val linkEncryption = path.int(7, 0) == 1
        // Accept only link-local IPv6 scoped to this P2P group, or Android's IPv4 owner.
        val ipv6 = credentials.optional(6)?.let(DirectOffer::linkLocalAddress)
        // Stock can take several seconds to finish provisioning the group.
        val frequency = credentials.int(4, 0).takeIf { it in 2412..2484 || it in 5000..5895 }
        var joined = false
        suspend fun connect(channel: Int?, timeout: Long) = context.withDirectGroup(
            name, password, host = false, frequency = channel ?: 0,
            fallback = channel != null && channel < 5000, scanAll = channel == null,
            joinTimeoutMs = timeout,
        ) { link ->
            joined = true
            linkTrace { "independent Direct offer ipv6=${ipv6 != null}" }
            link.withOwnerSocket(port, timeoutMs = 1000, ipv6 = ipv6) { socket ->
                switch(socket, link, linkEncryption) { next ->
                    next.write(event(4, endpoint = localId, linkEncryption = linkEncryption))
                    if (path.int(9, 0) == 1) {
                        val ack = Offline(next.read(8192))
                        require(ack.type == 4 && ack.body.int(1) == 6)
                    }
                }
            }
        }
        // Scan the offered channel first. Some peers omit it or advertise a
        // channel the client can't use. Keep the full scan within the old
        // negotiation budget, without ever retrying the handshake.
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            connect(frequency, if (frequency == null) 12000 else 3000)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (joined || frequency == null || e !is IOException && e !is TimeoutCancellationException) throw e
            val remaining = 12000 - (android.os.SystemClock.elapsedRealtime() - started)
            if (remaining <= 0) throw e
            linkTrace { "independent retry all channels" }
            connect(null, remaining)
        }
    }

    fun close() { group?.cancel() }
}
