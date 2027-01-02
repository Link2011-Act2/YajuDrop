package jp.linkserver.yajudrop.transfer.lan

import jp.linkserver.yajudrop.container.pump
import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.Proxy
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class LocalClient(private val me: Peer, private val identity: Identity,
    sockets: SocketFactory = SocketFactory.getDefault()) {
    private val noContent = JSONObject()
    private val base = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).socketFactory(sockets)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(6, TimeUnit.SECONDS).writeTimeout(35, TimeUnit.SECONDS)
        .readTimeout(100, TimeUnit.SECONDS).build()

    private fun client(pin: String?, verified: (String) -> Unit = {}): OkHttpClient {
        val trust = PeerTrust(pin)
        return base.newBuilder().sslSocketFactory(identity.context(trust).socketFactory, trust)
            .hostnameVerifier { _, session ->
                val leaf = session.peerCertificates.singleOrNull() as? X509Certificate
                val actual = leaf?.fingerprint() ?: return@hostnameVerifier false
                if (pin != null && !actual.equals(pin, true)) return@hostnameVerifier false
                verified(actual)
                true
            }.build()
    }

    private suspend fun request(
        client: OkHttpClient, host: String, port: Int, path: String,
        json: JSONObject = JSONObject(), query: Map<String, String> = emptyMap(),
        body: RequestBody? = null,
    ): JSONObject = suspendCancellableCoroutine { continuation ->
        val url = HttpUrl.Builder().scheme("https").host(localAddress(host).hostAddress!!)
            .port(port).encodedPath(ROOT + path).apply {
                query.forEach { (k, v) -> addQueryParameter(k, v) }
            }.build()
        val call = client.newCall(Request.Builder().url(url)
            .post(body ?: json.toString().toRequestBody("application/json".toMediaType())).build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        when (it.code) {
                            401 -> throw PinRequired()
                            403 -> throw Rejected()
                            409 -> throw Busy()
                            429 -> throw Busy()
                            422 -> throw jp.linkserver.yajudrop.container.InvalidContainer()
                        }
                        if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                        if (it.code == 204 && path == "prepare-upload") return@use noContent
                        val data = ByteArrayOutputStream()
                        it.body?.byteStream()?.pump(MAX_JSON.toLong()) { b, n, _ -> data.write(b, 0, n) }
                        val reply = if (path == "upload" || path == "cancel") JSONObject()
                            else jsonObject(data.toString("UTF-8"))
                        reply
                    }
                    continuation.resume(result)
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                }
            }
        })
    }

    suspend fun register(host: String, port: Int = PORT, pin: String? = null): Peer {
        var fp: String? = null
        val result = request(client(pin) { fp = it }.newBuilder().readTimeout(6, TimeUnit.SECONDS).build(),
            host, port, "register", me.json())
        return result.peer(host, fp ?: throw PeerChanged(), port)
    }

    internal suspend fun sample(peer: Peer, extended: Boolean = false, trace: (String) -> Unit = {}): LanSample {
        require(peer.canCompare && peer.yaju && peer.discoveryId.isNotEmpty() && peer.fingerprint.length == 64)
        val pool = ConnectionPool(1, 700, TimeUnit.MILLISECONDS)
        val check = client(peer.fingerprint).newBuilder().connectionPool(pool)
            .callTimeout(6, TimeUnit.SECONDS).build()
        var elapsed = 0L
        var written = 0L
        suspend fun measure(burst: Boolean): JSONObject {
            val packet = LinkSample.packet()
            val copies = if (burst) LinkSample.BURST / packet.size else 1
            var started = 0L
            val probe = object : RequestBody() {
                override fun contentType() = "application/octet-stream".toMediaType()
                override fun contentLength() = packet.size.toLong() * copies
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) {
                    started = System.nanoTime()
                    repeat(copies) { sink.write(packet) }
                    written = System.nanoTime() - started
                }
            }
            val begin = System.nanoTime()
            val reply = try {
                request(check, peer.address, peer.port, if (burst) "yaju-burst" else "yaju-probe",
                    query = if (!burst && extended) mapOf("stage" to "2") else emptyMap(), body = probe)
            } catch (e: InterruptedIOException) {
                // OkHttp's call deadline is an InterruptedIOException, unlike a
                // socket timeout. Preserve the cause for the identity checks.
                currentCoroutineContext().ensureActive()
                throw SocketTimeoutException().apply { initCause(e) }
            }
            if (reply.optString("ack") != LinkSample.id(packet) || reply.optString("session") != peer.discoveryId)
                throw PeerChanged()
            elapsed = (System.nanoTime() - started).coerceAtLeast(1)
            trace("sample bytes=${probe.contentLength()} setupNs=${started - begin} bodyNs=$elapsed writeNs=$written tailNs=${reply.optLong("tailNs", 0)}")
            return reply
        }
        val reply = measure(false)
        val burst = if (extended) reply.optInt("burst", -1) else -1
        val tail = LinkSample.duration(reply.optLong("tailNs", 0), elapsed, written, false)
        return LanSample(elapsed, tail,
            direct = when (burst) {
                0 -> false
                LinkSample.BURST -> true
                else -> null
            },
            refine = if (burst != LinkSample.BURST) null else suspend {
                val next = measure(true)
                LinkSample.duration(next.optLong("tailNs", 0), elapsed, written, true)
            }, release = pool::evictAll)
    }

    suspend fun send(peer: Peer, payload: Outgoing, events: TransferEvents, onRequest: (() -> Unit)? = null) {
        require(peer.fingerprint.length == 64)
        val pinned = client(peer.fingerprint) { actual ->
            if (!peer.yaju) events.verification(verificationCode(identity.fingerprint, actual))
        }
        val client = if (onRequest == null) pinned else pinned.newBuilder()
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .eventListener(object : EventListener() {
                override fun requestHeadersStart(call: Call) { onRequest() }
            }).build()
        val items = payload.originals.map { part ->
            WireItem(java.util.UUID.randomUUID().toString(), part.file, part.entry.name, part.entry.mime, part.entry.size)
        }.ifEmpty { listOf(WireItem(payload.id, payload.file, payload.name, "image/png", payload.encodedSize)) }
        val message = payload.message && items.size == 1 && items.first().size in 1L..MAX_PREVIEW.toLong()
        val descriptors = JSONObject()
        for (item in items) {
            val descriptor = JSONObject().put("fileName", item.name).put("id", item.id)
                .put("size", item.size).put("fileType", item.mime)
            if (message) descriptor.put("preview", item.file.readText(Charsets.UTF_8))
            descriptors.put(item.id, descriptor)
        }
        val offer = JSONObject().put("info", me.json()).put("files", descriptors)
        if (peer.yajuModel && peer.canPreviewNames) {
            payload.namePreview().takeIf { it.isNotEmpty() }?.let { offer.put("yajuNames", it) }
        }
        var pin: String? = null
        var reply: JSONObject? = null
        while (reply == null) {
            try {
                val query = pin?.let { mapOf("pin" to it) }.orEmpty()
                reply = request(client, peer.address, peer.port, "prepare-upload", offer, query)
            } catch (_: PinRequired) {
                pin = withTimeout(90000) { events.pin(peer.alias, pin != null) }
            }
        }
        // Inline messages may finish in prepare-upload without an upload session.
        if (reply === noContent) {
            if (!message) throw Rejected()
            events.bytes(payload.encodedSize, payload.encodedSize)
            return
        }
        val session = reply.getString("sessionId")
        try {
            val tokens = reply.getJSONObject("files")
            if (items.any { tokens.optString(it.id).isEmpty() }) throw Rejected()
            payload.afterApproval()
            val uploadClient = client.newBuilder()
                .writeTimeout(TRANSFER_IDLE_MS, TimeUnit.MILLISECONDS)
                .readTimeout(TRANSFER_IDLE_MS, TimeUnit.MILLISECONDS)
                .build()
            var sent = 0L
            events.bytes(0, payload.encodedSize)
            for (item in items) {
                val params = mapOf("sessionId" to session, "fileId" to item.id, "token" to tokens.getString(item.id))
                val offset = sent
                val upload = object : RequestBody() {
                    override fun contentType() = "application/octet-stream".toMediaType()
                    override fun contentLength() = item.size
                    override fun isOneShot() = true
                    override fun writeTo(sink: BufferedSink) {
                        item.file.inputStream().use {
                            it.pump(item.size) { bytes, n, total ->
                                sink.write(bytes, 0, n)
                                events.bytes(offset + total, payload.encodedSize)
                            }
                        }
                    }
                }
                request(uploadClient, peer.address, peer.port, "upload", query = params, body = upload)
                sent += item.size
            }
        } catch (e: Exception) {
            withContext(NonCancellable) {
                runCatching { withTimeout(2500) {
                    request(client, peer.address, peer.port, "cancel", query = mapOf("sessionId" to session))
                } }
            }
            throw e
        }
    }
}

private data class WireItem(val id: String, val file: java.io.File, val name: String, val mime: String, val size: Long)
