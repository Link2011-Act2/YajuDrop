package jp.linkserver.yajudrop.transfer.mta

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import jp.linkserver.yajudrop.container.*
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.lan.*
import jp.linkserver.yajudrop.transfer.quickshare.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.*
import jp.linkserver.yajudrop.transfer.Route
import org.json.JSONObject
import java.io.*
import java.net.*
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import javax.net.SocketFactory

private suspend fun Context.directNetwork(local: InetAddress): Network? {
    val manager = getSystemService(ConnectivityManager::class.java)
    val iface = NetworkInterface.getByInetAddress(local)?.name ?: return null
    val result = CompletableDeferred<Network>()
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) {
            if (props.interfaceName == iface) result.complete(network)
        }
    }
    val request = NetworkRequest.Builder().clearCapabilities().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
    if (Build.VERSION.SDK_INT >= 35) request.addCapability(NetworkCapabilities.NET_CAPABILITY_LOCAL_NETWORK)
    manager.registerNetworkCallback(request.build(), callback)
    try { return withTimeoutOrNull(400) { result.await() } }
    finally { manager.unregisterNetworkCallback(callback) }
}

private class BoundSockets(private val local: InetAddress, private val network: Network?) : SocketFactory() {
    override fun createSocket() = Socket().apply {
        bind(InetSocketAddress(local, 0))
        // A VPN may disallow explicit network selection. Keep the P2P source
        // address and let Android apply its normal routing policy in that case.
        try {
            network?.bindSocket(this)
        } catch (_: SocketException) {
            linkTrace { "MTA network binding unavailable" }
        }
    }
    override fun createSocket(host: String, port: Int) = Socket(host, port, local, 0)
    override fun createSocket(host: InetAddress, port: Int) = Socket(host, port, local, 0)
    override fun createSocket(h: String, p: Int, l: InetAddress, n: Int) = createSocket(h, p)
    override fun createSocket(h: InetAddress, p: Int, l: InetAddress, n: Int) = createSocket(h, p)
}

internal fun unpackMta(stream: InputStream, dir: File, count: Int, total: Long,
    progress: (Long) -> Unit): List<Part> {
    require(count in 1..MAX_FILES && total in 0..MAX_CONTENT)
    val parts = mutableListOf<Part>()
    var done = 0L
    ZipInputStream(stream.buffered(128 * 1024)).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            val name = entry.name.substringAfterLast('/')
            require(parts.size < count && !entry.isDirectory && name.validEntryName())
            val mime = URLConnection.guessContentTypeFromName(name) ?: "application/octet-stream"
            // Inflater can return just a few hundred bytes per read. Batch writes and progress.
            val input = BufferedInputStream(zip, 2 * BLOCK)
            val part = input.stage(File(dir, "mta-${parts.size}"), name, mime, total - done) { progress(done + it) }
            parts.add(part)
            done += part.entry.size
        }
    }
    require(parts.size == count && done == total)
    return parts
}

private class Destination(val dir: File, val events: TransferEvents)

private class MtaOffer(meta: JSONObject, address: String) : Incoming {
    override val peer = Peer(Route.MTA, meta.getString("senderName").displayName().ifBlank { "MTA" }, address)
    override val size = meta.getLong("totalSize").also { require(it in 0..MAX_CONTENT) }
    private val first = meta.getString("fileName").also { require(it.validEntryName()) }
    override val names = List(meta.getInt("fileCount").also { require(it in 1..MAX_FILES) }) {
        if (it == 0) first else "…"
    }
    val decision = CompletableDeferred<Destination?>()
    val files = CompletableDeferred<List<Part>>()
    override fun reject() { decision.complete(null) }
    override suspend fun receive(dir: File, events: TransferEvents): List<Part> {
        if (!decision.complete(Destination(dir, events))) throw TransferStopped()
        try { return files.await() } finally { files.cancel() }
    }
}

internal suspend fun Context.receiveMta(config: JSONObject, pending: (Incoming) -> Boolean, clear: (Incoming) -> Unit) {
    withDirectGroup(config.getString("ssid"), config.getString("psk"), false, scanAll = true,
        joinTimeoutMs = 15000, retryBand = false) { group ->
        val host = "${group.owner.hostAddress}:${config.getInt("port")}"
        val fingerprint = CompletableDeferred<String>()
        val trust = PeerTrust()
        val direct = try { directNetwork(group.local) } catch (_: SecurityException) { null }
        linkTrace { "MTA Direct network found=${direct != null}" }
        val client = OkHttpClient.Builder().socketFactory(BoundSockets(group.local, direct))
            .sslSocketFactory(androidIdentity().context(trust).socketFactory, trust)
            .hostnameVerifier { _, session ->
                fingerprint.complete((session.peerCertificates.first() as X509Certificate).fingerprint())
                true
            }.proxy(Proxy.NO_PROXY)
            .followRedirects(false).followSslRedirects(false).connectTimeout(5, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
        val inbox = Channel<String>(8)
        val ws = client.newWebSocket(Request.Builder().url("wss://$host/websocket").build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.length > 65536 || !inbox.trySend(text).isSuccess) webSocket.cancel()
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { inbox.close(t) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { inbox.close() }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { inbox.close() }
        })
        try {
            suspend fun next(): Message = withTimeout(15000) { Message.parse(inbox.receive()) }
            var msg = next()
            if (msg.name.equals("versionNegotiation", true)) {
                ws.send("""ack:${msg.id}:${msg.name}?{"version":1,"threadLimit":1}""")
                msg = next()
            }
            require(msg.name.equals("sendRequest", true))
            val id = msg.body.optString("taskId", msg.body.optString("id"))
            require(id.matches(Regex("[a-zA-Z0-9_-]{1,128}")))
            val offer = MtaOffer(msg.body, host)
            ws.send("ack:${msg.id}:${msg.name}")
            fun status(code: Int, reason: String) {
                val body = JSONObject().put("taskId", id).put("id", id).put("type", code).put("reason", reason)
                ws.send("action:99:status?$body")
            }
            try {
                if (!pending(offer)) offer.reject()
                val dest = withTimeoutOrNull(TRANSFER_IDLE_MS) {
                    kotlinx.coroutines.selects.select<Destination?> {
                        offer.decision.onAwait { it }
                        inbox.onReceiveCatching { null }
                    }
                }
                if (dest == null) {
                    status(3, "user refuse")
                    return@withDirectGroup
                }
                val pin = fingerprint.await()
                val pinned = client.newBuilder().hostnameVerifier { _, session ->
                    (session.peerCertificates.first() as X509Certificate).fingerprint() == pin
                }.build()
                val call = pinned.newCall(Request.Builder().url("https://$host/download?taskId=$id").build())
                offer.files.invokeOnCompletion { if (it != null) call.cancel() }
                dest.events.link(TransferLink(TransferMedium.DIRECT, group.frequency, false, false))
                dest.events.bytes(0, offer.size, true)
                val parts = Closeable { call.cancel() }.during {
                    bulkWifiLock(offer.size).use {
                        call.execute().use { response ->
                            if (!response.isSuccessful) throw TransferStopped()
                            unpackMta(checkNotNull(response.body).byteStream(), dest.dir, offer.names.size, offer.size) {
                                dest.events.bytes(it, offer.size, true)
                            }
                        }
                    }
                }
                status(1, "ok")
                withTimeoutOrNull(1500) { inbox.receiveCatching() }
                offer.files.complete(parts)
            } catch (e: Exception) {
                offer.files.completeExceptionally(e)
                throw e
            } finally {
                clear(offer)
                offer.files.completeExceptionally(TransferStopped())
            }
        } finally {
            ws.close(1000, null)
            client.connectionPool.evictAll()
        }
    }
}
