package jp.linkserver.yajudrop.transfer.quickshare

import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.SystemClock
import jp.linkserver.yajudrop.container.*
import jp.linkserver.yajudrop.data.utf8Prefix
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.lan.androidIdentity
import kotlinx.coroutines.*
import java.io.*
import java.util.concurrent.atomic.AtomicLong

/** One mutually authenticated control stream and, optionally, a P2P data socket. */
internal class BleSession(private val context: Context, private val alias: String, private val id: String) {
    private lateinit var abort: () -> Unit
    private lateinit var tls: BleTls
    private var radio: AutoCloseable? = null
    private val deadline = AtomicLong()
    private fun budget(ms: Long) = deadline.set(SystemClock.elapsedRealtime() + ms)
    private val capability = DirectLink.capability(context)
    private var remote: ShareFrame.DirectKey? = null

    @Suppress("MissingPermission")
    suspend fun run(socket: BluetoothSocket, sending: Boolean, body: suspend (String) -> Unit) =
        withContext(Dispatchers.IO) {
            socket.use {
                abort = { runCatching { socket.close() } }
                budget(5500)
                val guard = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        while (isActive) {
                            delay(200)
                            if (SystemClock.elapsedRealtime() >= deadline.get()) throw java.net.SocketTimeoutException()
                        }
                    } finally {
                        runCatching { socket.close() }
                    }
                }
                try {
                    if (sending) {
                        try {
                            socket.connect()
                        } catch (e: IOException) {
                            currentCoroutineContext().ensureActive()
                            throw LinkUnavailable().apply { initCause(e) }
                        }
                    }
                    linkTrace { "request initiated incoming=${!sending} ble" }
                    tls = BleTls(androidIdentity(), sending, socket.inputStream, socket.outputStream)
                    linkTrace { "control connected ble" }
                    val pin = tls.authenticate()
                    budget(5000)
                    linkTrace { "control paired ble" }
                    body(pin)
                } catch (e: Exception) {
                    linkTrace { "BLE session failed type=${e.javaClass.simpleName}" }
                    throw e
                } finally {
                    guard.cancel()
                    radio?.close()
                }
            }
        }

    private fun write(bytes: ByteArray) {
        require(bytes.size in 1..32768)
        tls.send(byteArrayOf((bytes.size shr 8).toByte(), bytes.size.toByte()) + bytes)
    }

    private fun read(limit: Int = 512): ByteArray {
        val size = tls.input.readUnsignedShort()
        if (size !in 1..limit) throw PeerChanged()
        return ByteArray(size).also { tls.input.readFully(it) }
    }

    private fun hello() = listOf(id, when {
        capability == null -> "off"
        capability.channels -> "channels"
        capability.onFiveGhz -> "five"
        else -> "auto"
    }, alias.displayName()).joinToString(" ")

    private fun parse(text: String): Peer {
        val parts = text.split(' ', limit = 3)
        if (parts.size != 3 || !parts[0].matches(Regex("[a-zA-Z0-9_-]{22}"))) throw PeerChanged()
        remote = when (parts[1]) {
            "off" -> null
            "channels" -> ShareFrame.DirectKey(false, true)
            "five" -> ShareFrame.DirectKey(true)
            "auto" -> ShareFrame.DirectKey(false)
            else -> throw PeerChanged()
        }
        return Peer(Route.NEARBY, parts[2].displayName(), "ble-" + parts[0], direct = true, discoveryId = parts[0])
    }

    private fun answer(yes: Boolean) = write(byteArrayOf(if (yes) 1 else 0))
    private fun requireYes() {
        when (read(1).single().toInt()) {
            0 -> throw Rejected()
            1 -> Unit
            else -> throw PeerChanged()
        }
    }

    suspend fun send(peer: Peer, payload: Outgoing, events: TransferEvents, trial: QuickTrial?, pin: String) {
        val target = parse(read().decodeToString(throwOnInvalidSequence = true))
        if (peer.discoveryId != target.discoveryId || peer.alias != target.alias.utf8Prefix(13).trim()) throw PeerChanged()
        if (trial != null) {
            budget(11000)
            val packet = LinkSample.packet()
            val start = System.nanoTime()
            write(packet)
            if (!read().contentEquals(LinkSample.ack(LinkSample.id(packet)))) throw PeerChanged()
            trial.elapsed.complete((System.nanoTime() - start).coerceAtLeast(1))
            withTimeout(8000) { trial.selected.await() }
        }
        payload.prepare?.let { prepare ->
            coroutineScope {
                val pulse = launch {
                    while (isActive) {
                        delay(2000)
                        write(byteArrayOf(2))
                        budget(10000)
                    }
                }
                try {
                    prepare()
                } finally {
                    pulse.cancelAndJoin()
                }
            }
        }
        val size = payload.file.length()
        write("$size ${payload.name} ${hello()}".encodeToByteArray())
        budget(70000)
        linkTrace { "confirmation sender" }
        coroutineScope {
            val accepted = async(Dispatchers.IO) { requireYes() }
            warm(size, this)
            val allow = events.confirm(target.alias, pin)
            answer(allow)
            if (!allow) {
                abort()
                throw CancellationException()
            }
            accepted.await()
        }
        transfer(payload.file, payload.name, size, events, true)
    }

    private data class Destination(val dir: File, val events: TransferEvents)

    suspend fun receive(pin: String, offer: (Incoming) -> Boolean, withdraw: (Incoming) -> Unit) {
        write(hello().encodeToByteArray())
        var packet = read(LinkSample.SIZE)
        if (LinkSample.isRequest(packet)) {
            write(LinkSample.ack(LinkSample.id(packet)))
            budget(10000)
            packet = read()
        }
        // Long encodes keep the control stream alive without making an offer.
        while (packet.contentEquals(byteArrayOf(2))) {
            budget(6000)
            packet = read()
        }
        if (packet.size > 512) throw PeerChanged()
        val parts = packet.decodeToString(throwOnInvalidSequence = true).split(' ', limit = 3)
        if (parts.size != 3 || !parts[1].isTransferPngName()) throw PeerChanged()
        val length = parts[0].toLongOrNull()?.takeIf { it in 256..MAX_CONTENT } ?: throw PeerChanged()
        val decision = CompletableDeferred<Destination?>()
        val result = CompletableDeferred<Part>()
        val owner = currentCoroutineContext().job
        val incoming = object : Incoming {
            override val peer = parse(parts[2])
            override val digits = pin
            override val names = listOf(parts[1])
            override val size = length
            override fun reject() { decision.complete(null) }
            override suspend fun receive(dir: File, events: TransferEvents): List<Part> {
                if (!decision.complete(Destination(dir, events))) throw TransferStopped()
                try {
                    return listOf(result.await())
                } finally {
                    if (!result.isCompleted) owner.cancel()
                }
            }
        }
        budget(70000)
        try {
            linkTrace { "confirmation receiver" }
            if (!withContext(Dispatchers.Main.immediate) { offer(incoming) }) throw Busy()
            val destination = coroutineScope {
                val accepted = async(Dispatchers.IO) { requireYes() }
                warm(length, this)
                val dest = decision.await()
                answer(dest != null)
                if (dest == null) {
                    abort()
                    throw Rejected()
                }
                accepted.await()
                dest
            }
            val file = destination.dir.quickFile(0)
            val staged = checkNotNull(transfer(file, parts[1], length, destination.events, false))
            // Android can discard the queued receipt if L2CAP closes immediately
            // after write(). The sender closes once it has read that receipt.
            coroutineScope {
                val limit = launch { delay(1500); abort() }
                try {
                    tls.input.read()
                } catch (_: IOException) {
                    // The complete, length-checked container is already staged.
                } finally {
                    limit.cancel()
                }
            }
            result.complete(staged)
        } catch (e: Exception) {
            result.completeExceptionally(e)
            throw e
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) { withdraw(incoming) }
        }
    }

    private fun warm(size: Long, scope: CoroutineScope) {
        if (size >= 256 * 1024 && capability != null && remote != null) radio = context.prepareRadio(scope)
    }

    private suspend fun transfer(file: File, name: String, size: Long, events: TransferEvents, sending: Boolean): Part? {
        budget(35000)
        var part: Part? = null
        val job = currentCoroutineContext().job
        var last = 0L
        fun progress(bytes: Long, fast: Boolean) {
            job.ensureActive()
            if (last == 0L) linkTrace { "first data sending=$sending" }
            val now = SystemClock.elapsedRealtime()
            if (now - last >= 60 || bytes == size) {
                budget(35000)
                events.bytes(bytes, size, fast)
                last = now
            }
        }
        fun copy(input: InputStream, output: (ByteArray, Int) -> Unit, fast: Boolean, activity: () -> Unit = {}) {
            events.bytes(0, size, fast)
            if (sending) {
                val total = file.inputStream().use { source ->
                    source.pump(size) { data, count, done ->
                        if (fast) {
                            output(data, count)
                        } else {
                            // Keep BLE records short enough for regular progress
                            // and cancellation even on slow LE links.
                            var offset = 0
                            while (offset < count) {
                                val end = minOf(offset + 2048, count)
                                tls.send(data.copyOfRange(offset, end))
                                offset = end
                                progress(done - count + offset, false)
                            }
                        }
                        if (fast) progress(done, true)
                    }
                }
                if (total != size) throw TransferStopped()
            } else {
                val bounded = object : FilterInputStream(input) {
                    var left = size
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (left == 0L) return -1
                        val n = super.read(b, off, minOf(left, len.toLong()).toInt())
                        if (n <= 0) throw EOFException()
                        left -= n
                        return n
                    }
                }.buffered()
                bounded.mark(256)
                events.preset(OpenYjtp.peek(bounded).preset)
                bounded.reset()
                part = bounded.stage(file, name, "image/png", size) { activity(); progress(it, fast) }
                if (part?.entry?.size != size) throw TransferStopped()
            }
            // Acknowledge staging over the independent BLE link before releasing Wi-Fi.
            if (sending) requireYes() else answer(true)
            if (!fast) linkTrace { "transfer complete" }
        }
        val local = capability
        val other = remote
        if (size >= 256 * 1024 && local != null && other != null) {
            val host = DirectOffer.host(sending, local.onFiveGhz, other.onFiveGhz)
            linkTrace { "channel selection host=$host" }
            val direct = DirectLink(context, { write(it) }, { ShareFrame.DirectControl(read()) })
            if (direct.open(host, local.channels && other.channels) { socket, activity ->
                copy(socket.inputStream, { b, n -> socket.outputStream.write(b, 0, n); activity() }, true, activity)
            }) return part
        }
        linkTrace { "BLE stream" }
        copy(tls.input, tls::send, false)
        return part
    }
}
