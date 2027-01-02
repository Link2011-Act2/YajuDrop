package jp.linkserver.yajudrop.transfer.lan

import jp.linkserver.yajudrop.container.*
import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.*
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal class Upload(
    override val peer: Peer, private val files: List<RemoteFile>, private val clientCert: String?,
    override val originalNames: List<String> = emptyList(),
    override val verification: String? = null,
    private val release: (Upload) -> Unit,
) : Incoming {
    val id = UUID.randomUUID().toString()
    override val clipboard = files.singleOrNull()?.preview != null
    override val names = files.map { it.name }
    override val size = files.sumOf { it.length }
    val approval = CompletableDeferred<Boolean>()
    private val complete = CompletableDeferred<List<Part>>()
    private val active = ConcurrentHashMap<String, Socket>()
    private val saved = ConcurrentHashMap<String, Part>()
    private val transferred = AtomicLong()
    private var lastByte = AtomicLong(System.nanoTime())
    private lateinit var events: TransferEvents
    private lateinit var folder: File

    fun response() = JSONObject().put("sessionId", id).put("files", JSONObject().apply {
        files.forEach { put(it.id, it.token) }
    })

    fun authorize(ip: String, cert: String?, session: String?) {
        requireHttp(ip == peer.address && session == id && clientCert == cert, 403)
    }

    override fun reject() = stop(Rejected())

    fun stop(reason: Throwable) {
        approval.complete(false)
        complete.completeExceptionally(reason)
        active.values.forEach { runCatching { it.close() } }
        release(this)
    }

    override suspend fun receive(dir: File, events: TransferEvents): List<Part> = coroutineScope {
        folder = dir
        this@Upload.events = events
        lastByte.set(System.nanoTime() + encodingGraceMs(size) * 1_000_000L)
        events.bytes(0, size)
        if (!approval.complete(true)) throw TransferStopped()
        val watchdog = launch {
            while (isActive) {
                delay(5000)
                if (System.nanoTime() - lastByte.get() >= TRANSFER_IDLE_MS * 1_000_000L) {
                    stop(java.net.SocketTimeoutException())
                    break
                }
            }
        }
        try {
            complete.await()
        } finally {
            watchdog.cancel()
            stop(TransferStopped())
        }
    }

    fun upload(socket: Socket, req: HttpRequest) {
        val index = files.indexOfFirst { it.id == req.query["fileId"] && it.token == req.query["token"] }
        requireHttp(index >= 0 && approval.isCompleted && !complete.isCompleted, 403)
        val f = files[index]
        requireHttp(req.length == null || req.length == f.length)
        requireHttp(active.putIfAbsent(f.id, socket) == null, 409)
        try {
            requireHttp(!saved.containsKey(f.id) && !complete.isCompleted, 409)
            val file = File(folder, "upload-$index")
            val stream = req.body.buffered(BLOCK)
            if (index == 0) {
                if (OpenINMU.marked(stream)) {
                    stream.mark(256)
                    val header = OpenINMU.peek(stream)
                    stream.reset()
                    events.preset(header.preset)
                    stream.mark(MAX_MANIFEST + 256)
                    val entries = OpenINMU.peekEntries(stream)
                    stream.reset()
                    if (files.size == 1) events.items(entries.first().name, entries.size)
                }
            }
            var previous = 0L
            val mime = if (f.preview != null) CLIP_MIME else f.mime
            val part = stream.stage(file, f.name, mime, f.length) { written ->
                if (complete.isCompleted) throw TransferStopped()
                lastByte.set(System.nanoTime())
                events.bytes(transferred.addAndGet(written - previous), size)
                previous = written
            }
            requireHttp(part.entry.size == f.length, 422)
            requireHttp(f.sha256 == null || part.entry.sha256.hex().equals(f.sha256, true), 422)
            if (f.preview != null) requireHttp(file.readBytes().contentEquals(f.preview.encodeToByteArray()), 422)
            socket.getOutputStream().reply(200)
            saved[f.id] = part
            if (saved.size == files.size) complete.complete(files.map { saved.getValue(it.id) })
        } catch (e: Exception) {
            if (e !is HttpError || e.status != 409) {
                active.remove(f.id)
                stop(if (e is HttpError && e.status == 422) InvalidContainer() else e)
            }
            throw e
        } finally {
            active.remove(f.id)
        }
    }
}
