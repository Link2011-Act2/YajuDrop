package jp.linkserver.yajudrop.transfer.quickshare

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import jp.linkserver.yajudrop.transfer.PeerChanged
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

private typealias StreamTransfer = suspend (SSLSocket, () -> Unit) -> Unit

/** Optional data socket for large YajuDrop-to-YajuDrop transfers only. Control stays
 * on the authenticated radio link. A failed join can fall back before the first byte. */
internal class DirectLink(
    private val context: Context,
    private val send: suspend (ByteArray) -> Unit,
    private val read: suspend () -> ShareFrame,
) {
    companion object {
        const val MIN_SIZE = 16L shl 20

        @Suppress("DEPRECATION")
        fun capability(context: Context): Boolean? {
            if (Build.VERSION.SDK_INT < 31 ||
                !context.packageManager.hasSystemFeature("android.hardware.wifi.direct")) return null
            return try {
                val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
                if (wifi.isWifiEnabled && wifi.is5GHzBandSupported) wifi.connectionInfo.frequency in 5000..5895
                else null
            } catch (_: SecurityException) { null }
        }
    }

    private suspend fun message(): String = withTimeout(10000) {
        val next = read() as? ShareFrame.DirectControl ?: throw PeerChanged()
        DirectOffer.decode(next.bytes)
    }

    suspend fun open(host: Boolean, transfer: StreamTransfer): Boolean =
        attempt(host, false, transfer) || attempt(host, true, transfer)

    private suspend fun attempt(host: Boolean, fallback: Boolean, transfer: StreamTransfer): Boolean {
        val offer = if (host) null else {
            val message = message()
            if (message == DirectOffer.SKIP) return false
            DirectOffer.parse(message).also {
                if (fallback != (it.frequency < 5000)) throw PeerChanged()
            }
        }
        val name = offer?.name ?: "DIRECT-" + UUID.randomUUID().toString().replace("-", "").take(16)
        val password = offer?.password ?: DirectOffer.secret()
        var committed = false
        try {
            @Suppress("DEPRECATION")
            val frequency = offer?.frequency ?: if (fallback) 0 else
                context.applicationContext.getSystemService(WifiManager::class.java)
                    .connectionInfo.frequency.takeIf { it in 5000..5895 } ?: 0
            return context.withDirectGroup(name, password, host, frequency, fallback) { link ->
                if (offer == null) {
                    val identity = withContext(Dispatchers.IO) { androidIdentity() }
                    val tls = identity.context(PeerTrust())
                    withContext(Dispatchers.IO) { ServerSocket(0, 1, link.local) }.use { listener ->
                        listener.soTimeout = 3000
                        val group = DirectOffer.Group(name, password, link.frequency, listener.localPort,
                            identity.fingerprint, DirectOffer.secret())
                        committed = true
                        send(DirectOffer.encode(group.message()))
                        when (message()) {
                            DirectOffer.SKIP -> return@withDirectGroup false
                            DirectOffer.JOINED -> Unit
                            else -> throw PeerChanged()
                        }
                        val socket = withContext(Dispatchers.IO) { listener.accept() }
                        secure(socket, tls, group, true, transfer)
                    }
                } else {
                    val tls = SSLContext.getInstance("TLS").apply {
                        init(null, arrayOf(PeerTrust(offer.fingerprint)), null)
                    }
                    link.withOwnerSocket(offer.port) { socket ->
                        committed = true
                        send(DirectOffer.encode(DirectOffer.JOINED))
                        secure(socket, tls, offer, false, transfer)
                    }
                }
                true
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (committed || e !is IOException && e !is TimeoutCancellationException &&
                e !is SecurityException && e !is UnsupportedOperationException) throw e
            send(DirectOffer.encode(DirectOffer.SKIP))
            return false
        }
    }

    private suspend fun secure(raw: Socket, tls: SSLContext, offer: DirectOffer.Group, host: Boolean,
        transfer: StreamTransfer) = raw.use {
        coroutineScope {
            // Closing the raw descriptor interrupts blocked TLS reads and writes on cancellation.
            val activity = AtomicLong(SystemClock.elapsedRealtime())
            val closer = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                try {
                    // SO_TIMEOUT only protects reads. A blocked write must also terminate.
                    while (isActive) {
                        delay(5000)
                        if (SystemClock.elapsedRealtime() - activity.get() >= 30000) throw SocketTimeoutException()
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
                        socket.startHandshake()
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
                        socket.soTimeout = 15000
                        transfer(socket) { activity.set(SystemClock.elapsedRealtime()) }
                    }
                }
            } finally {
                closer.cancel()
            }
        }
    }
}
