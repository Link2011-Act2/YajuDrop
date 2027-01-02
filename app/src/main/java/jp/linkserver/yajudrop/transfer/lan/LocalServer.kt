package jp.linkserver.yajudrop.transfer.lan

import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.*
import org.json.JSONException
import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

class LocalServer(
    identity: Identity, alias: String, bind: InetAddress, port: Int,
    private val found: (Peer) -> Unit,
    private val offer: (Incoming) -> Boolean,
    private val failure: (Exception) -> Unit,
    private val withdraw: (Incoming) -> Unit = {},
    discoveryId: String = "",
    private val directAvailable: () -> Boolean = { false },
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val current = AtomicReference<Upload?>()
    @Volatile private var advertising = true
    private val sockets = ConcurrentHashMap.newKeySet<SSLSocket>()
    private val server = (identity.context(PeerTrust()).serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
        reuseAddress = true
        wantClientAuth = true
        enabledProtocols = supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
        try {
            bind(InetSocketAddress(bind, port), 12)
        } catch (e: IOException) {
            close()
            throw e
        }
    }
    val me = Peer(Route.LAN, alias.displayName(), bind.hostAddress!!, server.localPort, identity.fingerprint,
        yajuModel = true, discoveryId = discoveryId, canCompare = discoveryId.isNotEmpty(), canPreviewNames = true)

    fun start() {
        scope.launch {
            try {
                while (isActive) {
                    val socket = server.accept() as SSLSocket
                    if (!socket.inetAddress.isLocal() || sockets.size >= 16 || !isActive) {
                        socket.close()
                        continue
                    }
                    sockets.add(socket)
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            yield()
                            socket.use { serve(it) }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            // TLS negotiation or writing the response failed for this peer only.
                        } finally {
                            sockets.remove(socket)
                            runCatching { socket.close() }
                        }
                    }
                }
            } catch (e: IOException) {
                if (isActive) failure(e)
            }
        }
    }

    fun stopAdvertising() {
        advertising = false
    }

    private suspend fun serve(socket: SSLSocket) {
        socket.soTimeout = 10000
        socket.startHandshake()
        val cert = runCatching {
            (socket.session.peerCertificates.first() as X509Certificate).fingerprint()
        }.getOrNull()
        val ip = socket.inetAddress.hostAddress!!
        val out = socket.outputStream
        try {
            val req = HttpRequest(socket.inputStream, out)
            requireHttp(advertising || req.path == "upload" || req.path == "cancel", 409)
            requireHttp(req.method == "POST" || (req.method == "GET" && req.path == "info"), 405)
            when (req.path) {
                "info" -> out.reply(200, me.json())
                "yaju-probe" -> {
                    requireHttp(me.canCompare && cert != null && req.length == LinkSample.SIZE.toLong())
                    val packet = ByteArray(LinkSample.SIZE)
                    val input = DataInputStream(req.body)
                    input.readFully(packet, 0, LinkSample.WARMUP)
                    val start = System.nanoTime()
                    input.readFully(packet, LinkSample.WARMUP, packet.size - LinkSample.WARMUP)
                    val tail = System.nanoTime() - start
                    requireHttp(LinkSample.isRequest(packet))
                    val ack = JSONObject().put("ack", LinkSample.id(packet)).put("session", me.discoveryId)
                    if (req.query["stage"] == "2") {
                        val enabled = directAvailable()
                        ack.put("tailNs", tail).put("burst", if (enabled) LinkSample.BURST else 0)
                        if (enabled) {
                            out.reply(200, ack, keepAlive = true)
                            burst(socket, packet)
                            return
                        }
                    }
                    out.reply(200, ack)
                }
                "register" -> {
                    val peer = req.json().peer(ip, cert)
                    if (peer.fingerprint != me.fingerprint) found(peer)
                    out.reply(200, me.json())
                }
                "prepare-upload" -> {
                    val descriptor = req.json()
                    val peer = descriptor.getJSONObject("info").peer(ip, cert)
                    val files = descriptor.getJSONObject("files").remoteFiles()
                    val names = if (descriptor.has("yajuNames") && peer.yajuModel) {
                        requireHttp(cert != null && files.singleOrNull()?.name?.isTransferPngName() == true)
                        parseNames(descriptor.getString("yajuNames"))
                    } else emptyList()
                    val code = if (!peer.yaju && cert != null) verificationCode(me.fingerprint, cert) else null
                    val upload = Upload(peer, files, cert, names, code) {
                        if (current.compareAndSet(it, null)) withdraw(it)
                    }
                    requireHttp(current.compareAndSet(null, upload), 409)
                    try {
                        requireHttp(offer(upload), 409)
                        // The sender has no session ID to cancel until we reply. After the
                        // complete request body this connection carries only our response.
                        // Observe a TLS close while the recipient is deciding. socket.use
                        // closes this read after the response, including on rejection.
                        socket.soTimeout = 75_000
                        val disconnect = scope.launch {
                            try {
                                socket.inputStream.read()
                            } catch (_: IOException) {
                                // A reset, like EOF, withdraws an unanswered request.
                            }
                            // Race the user's accept atomically. A normal close after
                            // approval belongs to the prepare request, not the upload.
                            if (isActive && upload.approval.complete(false)) upload.stop(TransferStopped())
                        }
                        val approved = try {
                            withTimeoutOrNull(75_000) { upload.approval.await() }
                        } finally {
                            disconnect.cancel()
                        }
                        requireHttp(approved == true, 403)
                        out.reply(200, upload.response())
                    } catch (e: Exception) {
                        upload.stop(e)
                        throw e
                    }
                }
                "upload", "cancel" -> {
                    val upload = current.get() ?: throw HttpError(409)
                    upload.authorize(ip, cert, req.query["sessionId"])
                    if (req.path == "cancel") {
                        upload.stop(TransferStopped())
                        out.reply(200)
                    } else {
                        socket.soTimeout = TRANSFER_IDLE_MS.toInt()
                        upload.upload(socket, req)
                    }
                }
                else -> throw HttpError(404)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            out.reply(when (e) {
                is HttpError -> e.status
                is JSONException, is IllegalArgumentException -> 400
                else -> 500
            })
        }
    }

    // Exactly one bounded continuation on this same client-certified socket.
    // No generic HTTP keep-alive, upload allocation, or approval side effects.
    private suspend fun burst(socket: SSLSocket, packet: ByteArray) = coroutineScope {
        val limit = launch {
            delay(750)
            runCatching { socket.close() }
        }
        try {
            socket.soTimeout = 600
            val req = HttpRequest(socket.inputStream, socket.outputStream)
            requireHttp(req.method == "POST" && req.path == "yaju-burst" &&
                req.length == LinkSample.BURST.toLong() && advertising)
            val input = DataInputStream(req.body)
            input.readFully(packet)
            requireHttp(LinkSample.isRequest(packet))
            val start = System.nanoTime()
            repeat(LinkSample.BURST / packet.size - 1) { input.readFully(packet) }
            val elapsed = System.nanoTime() - start
            requireHttp(LinkSample.isRequest(packet))
            socket.outputStream.reply(200, JSONObject().put("ack", LinkSample.id(packet))
                .put("session", me.discoveryId).put("tailNs", elapsed))
        } finally {
            limit.cancel()
        }
    }

    override fun close() {
        scope.cancel()
        current.getAndSet(null)?.stop(TransferStopped())
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
    }
}
