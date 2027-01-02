package jp.linkserver.yajudrop.transfer.quickshare

import android.content.Context
import androidx.core.content.edit
import android.net.wifi.WifiAvailableChannel
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import jp.linkserver.yajudrop.transfer.DIRECT_READ_MS
import jp.linkserver.yajudrop.transfer.TRANSFER_IDLE_MS
import jp.linkserver.yajudrop.transfer.PeerChanged
import jp.linkserver.yajudrop.transfer.RadioProfile
import jp.linkserver.yajudrop.transfer.lan.PeerTrust
import jp.linkserver.yajudrop.transfer.lan.androidIdentity
import kotlinx.coroutines.*
import java.io.DataInputStream
import java.io.IOException
import java.net.*
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.*

private typealias StreamTransfer = suspend (SSLSocket, ByteArray, () -> Unit) -> Unit

// Exchanged in the OpenYJTNP hello, separate from public Quick Share pairing.
internal enum class DirectCapability(val wireName: String) {
    FIVE("five"), CHANNELS("channels"), AUTO("auto");

    companion object {
        fun parse(name: String) = if (name == "off") null
            else entries.firstOrNull { it.wireName == name } ?: throw PeerChanged()
    }
}

/** Optional data socket for large YajuDrop-to-YajuDrop transfers only. Control stays
 * on the authenticated radio link. A failed join can fall back before the first byte. */
internal class DirectLink(
    private val context: Context,
    private val send: suspend (ByteArray) -> Unit,
    private val read: suspend () -> ByteArray,
    private val encodingGrace: Long = 0,
    private val dualStack: Boolean = false,
    private val sixGHz: Boolean = false,
) {
    var isOwner = false
        private set
    var frequencyMhz = 0
        private set
    val band get() = when {
        DirectChannels.isSixGHz(frequencyMhz) -> 6
        frequencyMhz >= 5000 -> 5
        else -> 2
    }

    companion object {
        fun supportsSixGHz(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < 36) return false
            return try {
                val p2p = context.getSystemService(android.net.wifi.p2p.WifiP2pManager::class.java)
                context.applicationContext.getSystemService(WifiManager::class.java)?.is6GHzBandSupported == true &&
                    p2p?.isWiFiDirectR2Supported == true && p2p.isPccModeSupported
            } catch (_: UnsupportedOperationException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }

        @Suppress("DEPRECATION")
        fun profile(context: Context, local: DirectCapability, remote: DirectCapability): RadioProfile {
            val mhz = try {
                context.applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo?.frequency ?: 0
            } catch (_: SecurityException) { 0 }
            val band = when (mhz) {
                in 2412..2484 -> 2
                in 5000..5895 -> 5
                else -> 0
            }
            val candidate = local == DirectCapability.FIVE || candidates(context).isNotEmpty()
            return RadioProfile(band, candidate, remote)
        }

        // Public WifiManager channel queries require inclusion of DFS channels.
        private const val FIVE_GHZ_WITH_DFS = 6

        @Suppress("DEPRECATION")
        private fun candidates(context: Context, negotiating: Boolean = false): Set<Int> {
            if (Build.VERSION.SDK_INT < 34) return emptySet()
            return try {
                val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
                // These are scan hints only. Some drivers report no GO entries
                // even for groups they can create. Never assume a channel is
                // allowed for hosting just because a client can scan it.
                val mode = WifiAvailableChannel.OP_MODE_WIFI_DIRECT_CLI
                val client = wifi.getUsableChannels(FIVE_GHZ_WITH_DFS, mode).map { it.frequencyMhz }
                val station = wifi.connectionInfo.frequency
                val usable = DirectChannels.candidates(station, client)
                if (!negotiating && (usable.isNotEmpty() || !DirectChannels.fast5GHz(station))) return usable
                // An unassociated client may only report DFS channels as usable.
                // Advertise regulatory client hints after approval only. The peer
                // can offer its active channel and Android still decides admission.
                val allowed = try {
                    wifi.getAllowedChannels(FIVE_GHZ_WITH_DFS, mode).map { it.frequencyMhz }
                } catch (_: UnsupportedOperationException) {
                    client
                } catch (_: SecurityException) {
                    client
                }
                DirectChannels.clientHints(station, allowed, negotiating, client).also {
                    if (negotiating) linkTrace { "channel exchange station=$station usable=${client.size} hints=${it.size}" }
                    else linkTrace { "prediction allowed station hint=${it.isNotEmpty()}" }
                }
            } catch (_: SecurityException) {
                emptySet()
            } catch (_: UnsupportedOperationException) {
                emptySet()
            } catch (_: IllegalArgumentException) {
                emptySet()
            }
        }

        @Suppress("DEPRECATION")
        fun capability(context: Context): DirectCapability? {
            if (Build.VERSION.SDK_INT < 31 ||
                !context.packageManager.hasSystemFeature("android.hardware.wifi.direct")) return null
            return try {
                val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
                if (!wifi.isWifiEnabled || !wifi.is5GHzBandSupported) return null
                val frequency = wifi.connectionInfo.frequency
                when {
                    Build.VERSION.SDK_INT >= 34 -> DirectCapability.CHANNELS
                    DirectChannels.fast5GHz(frequency) -> DirectCapability.FIVE
                    else -> DirectCapability.AUTO
                }
            } catch (_: SecurityException) { null }
        }
    }

    private suspend fun message(): String = withTimeout(10000) {
        DirectOffer.decode(read())
    }

    var rankedOwner = false
        private set

    suspend fun open(host: Boolean, negotiateChannels: Boolean, owner: DirectOwner?, bytes: Long,
        transfer: StreamTransfer): Boolean {
        if (negotiateChannels) {
            // Exchange only after both users accept. Never publish channel lists in discovery.
            val local = withContext(Dispatchers.IO) { candidates(context, negotiating = true) }
            val channels = DirectChannels.encode(local)
            send(DirectOffer.encode(if (owner == null) channels else "${owner.rate} $channels"))
            val response = message()
            val peer = DirectChannels.decode(if (owner == null) response else response.substringAfter(' '))
            val preferred = owner?.let {
                val remote = response.substringBefore(' ').toInt()
                require(remote in -1..DirectOwner.MAX_RATE)
                it.prefer(remote, bytes, local.size, peer.size)
            }
            linkTrace { "channel exchange common=${local.intersect(peer).size} preferOwner=$preferred" }
            val plans = DirectChannels.plan(host, local, peer, preferred)
            if (sixGHz) {
                val first = plans.first().host
                for (role in listOf(first, !first)) {
                    rankedOwner = preferred != null && role
                    if (attempt(role, false, 0, transfer, useSix = true)) return true
                }
            }
            for (plan in plans) {
                rankedOwner = preferred != null && plan.host
                if (attempt(plan.host, false, plan.frequency, transfer)) return true
            }
        } else if (attempt(host, false, 0, transfer)) return true
        rankedOwner = false
        return attempt(host, true, 0, transfer)
    }

    private suspend fun attempt(host: Boolean, fallback: Boolean, preferred: Int, transfer: StreamTransfer,
        useSix: Boolean = false): Boolean {
        val waitingSince = SystemClock.elapsedRealtime()
        val offer = if (host) null else {
            val message = message()
            if (message == DirectOffer.SKIP) return false
            DirectOffer.parse(message, dualStack).also {
                if (fallback != (it.frequency < 5000) || useSix != DirectChannels.isSixGHz(it.frequency)) throw PeerChanged()
            }
        }
        val name = offer?.name ?: "DIRECT-" + UUID.randomUUID().toString().replace("-", "").take(16)
        val password = offer?.password ?: DirectOffer.secret()
        var committed = false
        try {
            @Suppress("DEPRECATION")
            val frequency = when {
                offer != null -> offer.frequency
                fallback || useSix -> 0
                preferred != 0 -> preferred
                else -> context.applicationContext.getSystemService(WifiManager::class.java)
                    .connectionInfo.frequency.takeIf(DirectChannels::fast5GHz) ?: 0
            }
            val scanAll = !host && DirectOffer.scanAll(frequency, SystemClock.elapsedRealtime() - waitingSince)
            // On a negotiated channel let the other device try hosting before
            // automatic selection can move us to an unusable channel.
            return context.withDirectGroup(name, password, host, frequency, fallback, scanAll,
                retryBand = preferred == 0 && !useSix, sixGHz = useSix) { link ->
                // A scan across all bands can join on a different channel
                // from the one announced by the owner before association.
                isOwner = link.isOwner
                frequencyMhz = link.frequency
                if (offer == null) {
                    if (!fallback && !useSix && link.frequency != preferred && !DirectChannels.fast5GHz(link.frequency)) {
                        throw IOException("Slow Wi-Fi Direct channel")
                    }
                    val identity = withContext(Dispatchers.IO) {
                        // YajuDrop clears this journal on normal completion.
                        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit(commit = true) {
                            putString(OWNED_GROUP, name)
                        }
                        androidIdentity()
                    }
                    val tls = identity.context(PeerTrust())
                    withContext(Dispatchers.IO) { ServerSocket(0, 1, link.local) }.use { v4 ->
                        (if (dualStack) v4.listenIPv6() else null).use { v6 ->
                            val group = DirectOffer.Group(name, password, link.frequency, v4.localPort,
                                identity.fingerprint, DirectOffer.secret(), v6?.inetAddress as? Inet6Address)
                            committed = true
                            send(DirectOffer.encode(group.message()))
                            val listener = when (message()) {
                                DirectOffer.SKIP -> return@withDirectGroup false
                                DirectOffer.JOINED -> v4
                                DirectOffer.JOINED_V6 -> v6 ?: throw PeerChanged()
                                else -> throw PeerChanged()
                            }
                            listener.soTimeout = 3000
                            retryHandshake {
                                linkTrace { "TCP accept" }
                                val socket = withContext(Dispatchers.IO) { listener.accept() }
                                secure(socket, tls, group, true, transfer)
                            }
                        }
                    }
                } else {
                    val tls = SSLContext.getInstance("TLS").apply {
                        init(null, arrayOf(PeerTrust(offer.fingerprint)), null)
                    }
                    retryHandshake {
                        linkTrace { "TCP connect" }
                        link.withOwnerSocket(offer.port, ipv6 = offer.ipv6) { socket ->
                            if (!committed) {
                                committed = true
                                val joined = if (socket.inetAddress is Inet6Address) DirectOffer.JOINED_V6 else DirectOffer.JOINED
                                send(DirectOffer.encode(joined))
                            }
                            secure(socket, tls, offer, false, transfer)
                        }
                    }
                }
                true
            }
        } catch (e: Exception) {
            linkTrace { "direct failed type=${e.javaClass.simpleName} committed=$committed" }
            currentCoroutineContext().ensureActive()
            if (committed || e !is IOException && e !is TimeoutCancellationException &&
                e !is SecurityException && e !is UnsupportedOperationException &&
                !(useSix && e is IllegalArgumentException)) throw e
            send(DirectOffer.encode(DirectOffer.SKIP))
            return false
        }
    }

    private class LostHandshake(val failure: IOException) : IOException(failure)

    private suspend fun retryHandshake(connect: suspend () -> Unit) {
        repeat(2) { attempt ->
            try {
                connect()
                return
            } catch (e: LostHandshake) {
                currentCoroutineContext().ensureActive()
                if (attempt != 0) throw e.failure
                linkTrace { "TLS retry type=${e.failure.javaClass.simpleName}" }
                delay(180)
            }
        }
    }

    private suspend fun secure(raw: Socket, tls: SSLContext, offer: DirectOffer.Group, host: Boolean,
        transfer: StreamTransfer) = raw.use {
        coroutineScope {
            // Closing the raw descriptor interrupts blocked TLS reads and writes on cancellation.
            val deadline = AtomicLong(SystemClock.elapsedRealtime() + 30_000) // TLS setup only
            val closer = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                try {
                    // SO_TIMEOUT only protects reads. A blocked write must also terminate.
                    while (isActive) {
                        delay(5000)
                        if (SystemClock.elapsedRealtime() >= deadline.get()) throw SocketTimeoutException()
                    }
                } finally {
                    runCatching { raw.close() }
                }
            }
            try {
                withContext(Dispatchers.IO) {
                    raw.soTimeout = 6000
                    val socket = tls.socketFactory.createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
                    socket.use {
                        socket.useClientMode = !host
                        socket.enabledProtocols = arrayOf("TLSv1.3")
                        linkTrace { "TLS start" }
                        try {
                            socket.startHandshake()
                        } catch (e: IOException) {
                            if (canRetryHandshake(e)) throw LostHandshake(e)
                            throw e
                        }
                        linkTrace { "TLS connected" }
                        // The client pins the owner's certificate. The owner requires the
                        // one-use ticket sent separately over the PIN-verified channel.
                        val ticket = offer.ticket.encodeToByteArray()
                        if (host) {
                            val presented = ByteArray(ticket.size)
                            DataInputStream(socket.inputStream).readFully(presented)
                            if (!MessageDigest.isEqual(ticket, presented)) throw PeerChanged()
                            socket.outputStream.write(1)
                        } else {
                            socket.outputStream.write(ticket)
                            if (socket.inputStream.read() != 1) throw PeerChanged()
                        }
                        socket.soTimeout = DIRECT_READ_MS + encodingGrace.toInt()
                        deadline.set(SystemClock.elapsedRealtime() + TRANSFER_IDLE_MS + encodingGrace)
                        linkTrace { "authenticated transfer start band=$band" }
                        var first = true
                        transfer(socket, ticket) {
                            if (first) {
                                first = false
                                socket.soTimeout = DIRECT_READ_MS
                            }
                            deadline.set(SystemClock.elapsedRealtime() + TRANSFER_IDLE_MS)
                        }
                        linkTrace { "transfer complete" }
                    }
                }
            } finally {
                closer.cancel()
            }
        }
    }
}
