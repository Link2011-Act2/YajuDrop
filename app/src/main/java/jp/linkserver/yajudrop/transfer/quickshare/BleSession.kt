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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal const val LEGACY_PROBE_MS = 15_000L
private const val SELECTION_MS = 3500L
private const val CONTROL_HANDSHAKE_MS = 5500L

internal suspend fun <T : Any, R> whileDeciding(
    decision: Deferred<T?>,
    requireYes: () -> Unit,
    answer: (Boolean) -> Unit,
    awaitInput: (() -> Boolean) -> Unit,
    abort: () -> Unit,
    transfer: suspend (T) -> R,
): R = coroutineScope {
    val accepted = CompletableDeferred<Unit>()
    val reader = launch(Dispatchers.IO) {
        try {
            requireYes()
            accepted.complete(Unit)
            val declining = decision.isCompleted && decision.await() == null
            awaitInput { declining || !decision.isCompleted }
        } catch (e: IOException) {
            // EOF is expected once the sender has read our refusal.
            if (!decision.isCompleted || decision.await() != null) throw e
        }
    }
    try {
        val destination = decision.await()
        answer(destination != null)
        if (destination == null) {
            // Closing L2CAP immediately can discard the queued refusal. The
            // existing reader observes peer close without a second TLS read.
            withTimeoutOrNull(800) { reader.join() }
            throw Rejected()
        }
        accepted.await()
        transfer(destination)
    } finally {
        // A cancelled coroutine cannot interrupt a blocking Bluetooth read.
        if (!reader.isCompleted) abort()
    }
}

// Once Direct is authenticated the sender has no more control records
// to send. EOF can interrupt a stranded Wi-Fi read. On BLE-only transfers
// the data reader owns the same stream until the receipt has been written.
internal suspend fun receivePayload(
    closeData: (() -> Unit)?,
    awaitClose: () -> Unit,
    abort: () -> Unit,
    stageAndAcknowledge: () -> Unit,
) = coroutineScope {
    val peer = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
        try {
            awaitClose()
        } catch (_: IOException) {
            // EOF after the receipt is the normal end of this exchange.
        } finally {
            closeData?.invoke()
        }
    }
    try {
        if (closeData != null) peer.start()
        stageAndAcknowledge()
        // Android can discard the queued receipt on immediate L2CAP close.
        withTimeoutOrNull(1500) { peer.join() }
    } finally {
        peer.cancel()
        if (!peer.isCompleted) abort()
    }
}

/** One mutually authenticated control stream and, optionally, a P2P data socket. */
internal class BleSession(private val context: Context, private val alias: String, private val id: String) {
    private lateinit var abort: () -> Unit
    private lateinit var tls: BleTls
    private var radio: AutoCloseable? = null
    private val deadline = AtomicLong()
    private fun budget(ms: Long) = deadline.set(SystemClock.elapsedRealtime() + ms)
    private val capability = DirectLink.capability(context)
    private var remote: DirectCapability? = null
    private var profile: RadioProfile? = null

    @Suppress("MissingPermission")
    suspend fun run(socket: BluetoothSocket, sending: Boolean, trial: QuickTrial? = null,
        body: suspend (String) -> Unit) =
        withContext(Dispatchers.IO) {
            socket.use {
                abort = { runCatching { socket.close() } }
                val opening = trial?.opening ?: AtomicBoolean()
                // Reopening L2CAP after repeated Direct transfers can take 8 s.
                // Keep the shorter deadline while LAN is still competing.
                val nearbyOnly = sending && (trial == null || trial.selected.isCompleted)
                budget(if (nearbyOnly) 10_000L else CONTROL_HANDSHAKE_MS)
                val guard = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        while (isActive) {
                            delay(200)
                            if (SystemClock.elapsedRealtime() >= deadline.get()) {
                                // A stalled connect has sent no application bytes.
                                if (opening.get()) throw LinkUnavailable()
                                throw java.net.SocketTimeoutException()
                            }
                        }
                    } finally {
                        runCatching { socket.close() }
                    }
                }
                try {
                    if (sending) {
                        fun checkGate() {
                            if (trial?.selected?.isCancelled == true) throw CancellationException("LAN selected")
                        }
                        opening.set(true)
                        try {
                            checkGate()
                            socket.connect()
                            if (nearbyOnly) budget(CONTROL_HANDSHAKE_MS)
                        } catch (e: IOException) {
                            currentCoroutineContext().ensureActive()
                            checkGate()
                            throw LinkUnavailable().apply { initCause(e) }
                        } finally {
                            opening.set(false)
                        }
                        currentCoroutineContext().ensureActive()
                        if (trial?.selected?.isCancelled == true) linkTrace { "BLE socket drained after LAN selection" }
                        checkGate()
                    }
                    linkTrace { "request initiated incoming=${!sending} ble" }
                    tls = BleTls(androidIdentity(), sending, socket.inputStream, socket.outputStream,
                        capability == DirectCapability.CHANNELS && DirectLink.supportsSixGHz(context))
                    linkTrace { "control connected ble" }
                    val pin = tls.authenticate()
                    // Older senders may still send a 24 KiB sample and wait
                    // up to 11 s for its acknowledgement after authentication.
                    budget(LEGACY_PROBE_MS)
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

    private fun hello() = listOf(id, capability?.wireName ?: "off", alias.displayName()).joinToString(" ")

    private fun parse(text: String): Peer {
        val parts = text.split(' ', limit = 3)
        if (parts.size != 3 || !parts[0].matches(Regex("[a-zA-Z0-9_-]{22}"))) throw PeerChanged()
        remote = DirectCapability.parse(parts[1])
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
        if (peer.fingerprint.isNotEmpty() && tls.peerFingerprint != peer.fingerprint) throw PeerChanged()
        val target = parse(read().decodeToString(throwOnInvalidSequence = true))
        if (peer.discoveryId != target.discoveryId || (peer.alias != target.alias && peer.alias != target.alias.utf8Prefix(13).trim())) throw PeerChanged()
        if (payload.encodedSize >= DIRECT_MIN && capability != null) {
            remote?.let {
                val key = DirectLink.profile(context, capability, it)
                profile = key
                val estimate = DirectHistory.sending.predict(key)
                trial?.estimate = estimate
                linkTrace { "prediction direct rate=${estimate.rate} p5=${estimate.fiveChance} setup=${estimate.setup} " +
                    "risk=${estimate.risk} n=${estimate.samples} ap=${key.stationBand} candidate=${key.fiveCandidate} remote=${key.remote}" }
            }
        }
        if (trial != null) {
            // The verified hello is enough to prepare this path. Do not
            // estimate Direct throughput using a BLE upload or create a group.
            trial.ready.complete(capability != null && remote != null)
            withTimeout(SELECTION_MS) { trial.selected.await() }
            currentCoroutineContext().ensureActive()
        }
        val size = payload.encodedSize
        write("$size ${payload.name} ${hello()}".encodeToByteArray())
        if (tls.previewNames) {
            val preview = payload.namePreview().encodeToByteArray()
            tls.send(java.nio.ByteBuffer.allocate(4 + preview.size).putInt(preview.size).put(preview).array())
        }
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
        coroutineScope {
            val ready = async(Dispatchers.IO) { payload.afterApproval() }
            transfer(payload.file, payload.name, size, events, true, ready)
        }
    }

    private data class Destination(val dir: File, val events: TransferEvents)

    suspend fun receive(pin: String, offer: (Incoming) -> Boolean, withdraw: (Incoming) -> Unit) {
        write(hello().encodeToByteArray())
        budget(LEGACY_PROBE_MS)
        var packet = read(LinkSample.SIZE)
        if (LinkSample.isRequest(packet)) {
            write(LinkSample.ack(LinkSample.id(packet)))
            budget(LEGACY_PROBE_MS)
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
            override val originalNames = if (tls.previewNames) {
                val bytes = tls.input.readInt()
                if (bytes !in 0..MAX_NAMES_BYTES) throw PeerChanged()
                parseNames(ByteArray(bytes).also { tls.input.readFully(it) }.decodeToString(throwOnInvalidSequence = true))
            } else emptyList()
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
            warm(length, CoroutineScope(currentCoroutineContext()))
            val staged = whileDeciding(decision, ::requireYes, ::answer, { waiting -> tls.awaitInput(waiting) }, abort) { dest ->
                val file = dest.dir.quickFile(0)
                checkNotNull(transfer(file, parts[1], length, dest.events, false))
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
        if (size >= DIRECT_MIN && capability != null && remote != null) radio = context.prepareRadio(scope)
    }

    private suspend fun transfer(file: File, name: String, size: Long, events: TransferEvents, sending: Boolean,
        ready: Deferred<Unit>? = null): Part? {
        val grace = encodingGraceMs(size)
        budget(TRANSFER_IDLE_MS + grace)
        var part: Part? = null
        val job = currentCoroutineContext().job
        var last = 0L
        var firstData = 0L
        fun progress(bytes: Long, fast: Boolean) {
            job.ensureActive()
            if (last == 0L) {
                firstData = SystemClock.elapsedRealtime()
                linkTrace { "first data sending=$sending" }
            }
            val now = SystemClock.elapsedRealtime()
            if (now - last >= 60 || bytes == size) {
                budget(TRANSFER_IDLE_MS)
                events.bytes(bytes, size, fast)
                last = now
            }
        }
        suspend fun copy(input: InputStream, output: (ByteArray, Int) -> Unit, fast: Boolean,
            activity: () -> Unit = {}, closeData: (() -> Unit)? = null) {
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
                requireYes()
            } else receivePayload(closeData, { tls.input.read() }, abort) {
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
                events.preset(OpenINMU.peek(bounded).preset)
                bounded.reset()
                part = bounded.stage(file, name, "image/png", size) { activity(); progress(it, fast) }
                if (part?.entry?.size != size) throw TransferStopped()
                answer(true)
            }
            if (!fast) linkTrace { "transfer complete" }
        }
        val local = capability
        val other = remote
        if (size >= DIRECT_MIN && local != null && other != null) {
            val host = DirectOffer.host(sending, local == DirectCapability.FIVE, other == DirectCapability.FIVE)
            linkTrace { "channel selection host=$host" }
            val direct = DirectLink(context, { write(it) }, { read() }, grace, tls.dualStack, tls.sixGHz)
            val channels = local == DirectCapability.CHANNELS && other == DirectCapability.CHANNELS
            val owner = if (channels && tls.ownerRates)
                DirectOwner(context, tls.peerFingerprint, tls.ownerTieBreak) else null
            val started = SystemClock.elapsedRealtime()
            if (direct.open(host, channels, owner, size) { socket, ticket, activity ->
                events.link(TransferLink(TransferMedium.DIRECT, direct.frequencyMhz,
                    socket.localAddress is java.net.Inet6Address, groupOwner = direct.isOwner,
                    widthReport = jp.linkserver.yajudrop.transfer.WidthReport(socket, ticket)))
                val setup = SystemClock.elapsedRealtime() - started
                ready?.await()
                val first = SystemClock.elapsedRealtime()
                copy(socket.inputStream, { b, n -> socket.outputStream.write(b, 0, n); activity() }, true, activity) {
                    runCatching { socket.close() }
                }
                val end = SystemClock.elapsedRealtime()
                val elapsed = end - first
                currentCoroutineContext().ensureActive()
                if (direct.rankedOwner && firstData > 0) owner?.record(size, end - firstData)
                profile?.let {
                    DirectHistory.sending.record(it, direct.band, setup, size, elapsed)
                    linkTrace { "observed direct band=${direct.band} setupMs=$setup bytes=$size dataMs=$elapsed" }
                }
            }) return part
            currentCoroutineContext().ensureActive()
            profile?.let {
                DirectHistory.sending.record(it, 0, SystemClock.elapsedRealtime() - started, 0, 0)
                linkTrace { "observed direct exhausted" }
            }
        }
        linkTrace { "BLE stream" }
        ready?.await()
        events.link(TransferLink(TransferMedium.BLE))
        copy(tls.input, tls::send, false)
        return part
    }
}
