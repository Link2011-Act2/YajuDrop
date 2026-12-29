package jp.linkserver.yajudrop.transfer.lan

import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.*
import org.json.JSONException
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
    val me = Peer(Route.LAN, alias.displayName(), bind.hostAddress!!, server.localPort, identity.fingerprint)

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
                "register" -> {
                    val peer = req.json().peer(ip, cert)
                    if (peer.fingerprint != me.fingerprint) found(peer)
                    out.reply(200, me.json())
                }
                "prepare-upload" -> {
                    val descriptor = req.json()
                    val peer = descriptor.getJSONObject("info").peer(ip, cert)
                    val upload = Upload(peer, descriptor.getJSONObject("files").remoteFiles(), cert) {
                        current.compareAndSet(it, null)
                    }
                    requireHttp(current.compareAndSet(null, upload), 409)
                    try {
                        requireHttp(offer(upload), 409)
                        requireHttp(withTimeoutOrNull(75000) { upload.approval.await() } == true, 403)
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
                        socket.soTimeout = 45000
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

    override fun close() {
        scope.cancel()
        current.getAndSet(null)?.stop(TransferStopped())
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
    }
}
