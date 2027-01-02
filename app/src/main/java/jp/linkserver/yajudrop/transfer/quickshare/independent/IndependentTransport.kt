package jp.linkserver.yajudrop.transfer.quickshare.independent

import android.content.Context
import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.container.Part
import jp.linkserver.yajudrop.data.Storage
import jp.linkserver.yajudrop.data.transferSpace
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.quickshare.*
import kotlinx.coroutines.*
import java.io.File
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

// Match the reporting cadence of ShareSession without posting a UI update
// for every packet. Keep the first bytes, a medium change and completion.
internal class RadioProgress(private val events: TransferEvents, private val clock: () -> Long = System::nanoTime) :
    TransferEvents by events {
    private var last: Long? = null
    private var fast: Boolean? = null

    override fun bytes(done: Long, total: Long, highBandwidth: Boolean?) {
        val now = clock()
        val previous = last
        if (previous != null && done < total && highBandwidth == fast && now - previous < 70_000_000) return
        if (done > 0) last = now
        fast = highBandwidth
        events.bytes(done, total, highBandwidth)
    }
}

internal class IndependentTransport(
    private val context: Context,
    private val local: ByteArray,
    found: (Peer) -> Unit,
    lost: (String) -> Unit,
    private val offer: (Incoming) -> Boolean,
    private val withdraw: (Incoming) -> Unit,
    failed: () -> Unit,
    stopped: () -> Unit,
) : RadioTransport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val busy = AtomicBoolean()
    private val id = buildString {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        repeat(4) { append(alphabet[random.nextInt(alphabet.length)]) }
    }
    private val discovery = Discovery(context, scope, id, local, found, lost, failed, stopped, ::incoming)
    override val scanning get() = discovery.scanning
    override suspend fun start() = discovery.start()
    override suspend fun discover() = discovery.search()
    override fun stopDiscovery() = discovery.stopSearch()
    override fun stopAdvertising() = discovery.stop()
    override fun close() {
        discovery.stop()
        scope.cancel()
    }

    private fun incoming(wire: Wire) {
        if (!scope.isActive || !busy.compareAndSet(false, true)) return wire.close()
        scope.launch(Dispatchers.IO) {
            var item: Offer? = null
            var failure: Exception = TransferStopped()
            try {
                val link = NearbyConnection(context, wire, id, local)
                link.run(false) { name ->
                    val intro = try {
                        withTimeout(20000) { ShareProtocol.readIntroduction { link.read() } }
                    } catch (e: UnsupportedShare) {
                        link.control(ShareProtocol.response(ShareProtocol.UNSUPPORTED))
                        throw e
                    }
                    if (Storage(context).work.transferSpace() < intro.size) {
                        link.control(ShareProtocol.response(ShareProtocol.NO_SPACE))
                        throw NoSpace()
                    }
                    val incoming = Offer(quickPeer(checkNotNull(name), "incoming", link.remoteTarget), link.pin, intro)
                    incoming.session = currentCoroutineContext().job
                    item = incoming
                    if (!withContext(Dispatchers.Main.immediate) { offer(incoming) }) incoming.reject()
                    val selection = try {
                        withTimeout(60000) { link.awaitDecision(incoming.decision) }
                    } catch (e: TimeoutCancellationException) {
                        link.control(ShareProtocol.response(ShareProtocol.TIMEOUT))
                        throw e
                    }
                    if (selection == null) {
                        link.control(ShareProtocol.response(ShareProtocol.REJECT))
                        throw Rejected()
                    }
                    val (directory, events) = selection
                    if (directory.transferSpace() < intro.size) {
                        link.control(ShareProtocol.response(ShareProtocol.NO_SPACE))
                        throw NoSpace()
                    }
                    link.bulk(intro.size, events) {
                        ReceivingFiles(intro, directory, RadioProgress(events)).use { files ->
                            events.bytes(0, intro.size, link.fast)
                            // Only a YajuDrop sender needs early acceptance to host.
                            link.hostUpgrade()
                            link.control(ShareProtocol.response(ShareProtocol.ACCEPT))
                            while (!files.complete) {
                                when (link.read(files)) {
                                    ShareFrame.Other, ShareFrame.Response(ShareProtocol.ACCEPT) -> Unit
                                    else -> throw TransferStopped()
                                }
                            }
                            runCatching { link.finish(false) }
                            currentCoroutineContext().ensureActive()
                            incoming.result.complete(files.result())
                        }
                    }
                }
            } catch (e: Exception) {
                failure = e
                traceError(e)
            } finally {
                wire.close()
                busy.set(false)
                item?.let { pending ->
                    pending.result.completeExceptionally(failure)
                    withContext(NonCancellable + Dispatchers.Main.immediate) { withdraw(pending) }
                }
            }
        }.also { job -> job.invokeOnCompletion { wire.close() } }
    }

    private class Offer(
        override val peer: Peer,
        override val digits: String,
        intro: ShareFrame.Introduction,
    ) : Incoming {
        override val names = intro.files.map { it.name }
        override val originalNames = if (peer.yaju) intro.originalNames else emptyList()
        override val clipboard = intro.text
        override val size = intro.size
        val decision = CompletableDeferred<Pair<File, TransferEvents>?>()
        val result = CompletableDeferred<List<Part>>()
        override fun reject() { decision.complete(null) }
        lateinit var session: Job
        override suspend fun receive(dir: File, events: TransferEvents): List<Part> {
            if (!decision.complete(dir to events)) throw TransferStopped()
            return try {
                result.await()
            } finally {
                if (!result.isCompleted) withContext(NonCancellable) { session.cancelAndJoin() }
            }
        }
    }

    override suspend fun send(peer: Peer, payload: Outgoing, events: TransferEvents) = withContext(Dispatchers.IO) {
        if (!busy.compareAndSet(false, true)) throw Busy()
        try {
            val (endpointId, wire) = discovery.connect(peer)
            wire.use {
                val link = NearbyConnection(context, wire, id, local)
                link.run(true) {
                    val originals = payload.originals
                    val files = if (originals.isEmpty()) listOf(
                        ShareFile(random.nextLong(), payload.name, payload.encodedSize, "image/png")
                    ) else originals.map { ShareFile(random.nextLong(), it.entry.name, it.entry.size, it.entry.mime) }
                    val text = payload.message && originals.size == 1 && payload.encodedSize in 1..32768
                    val intro = ShareFrame.Introduction(files, text)
                    require(intro.size == payload.encodedSize)
                    link.control(ShareProtocol.introduction(files, if (text) context.getString(R.string.message) else null,
                        ShareProtocol.preview(peer, payload)))
                    withTimeout(60000) {
                        if (!events.confirm(peer.alias, link.pin)) {
                            link.control(ShareProtocol.cancel())
                            throw Rejected()
                        }
                        link.control(ShareProtocol.response(ShareProtocol.ACCEPT))
                        when ((link.read() as? ShareFrame.Response)?.status) {
                            ShareProtocol.ACCEPT -> Unit
                            ShareProtocol.REJECT -> throw Rejected()
                            ShareProtocol.NO_SPACE -> throw NoSpace()
                            ShareProtocol.TIMEOUT -> throw SocketTimeoutException()
                            ShareProtocol.UNSUPPORTED -> throw UnsupportedShare()
                            else -> throw TransferStopped()
                        }
                    }
                    link.approved(endpointId)
                    link.bulk(intro.size, events) {
                        link.sendFiles {
                            payload.afterApproval()
                            events.bytes(0, intro.size, link.fast)
                            link.control(ShareProtocol.startTransfer())
                            val progress = RadioProgress(events)
                            var sent = 0L
                            for ((index, file) in files.withIndex()) {
                                val source = originals.getOrNull(index)?.file ?: payload.file
                                val type = if (text) 1 else 2
                                source.inputStream().use { input ->
                                    var offset = 0L
                                    // Stock FILE payloads on Wi-Fi use 512 KiB chunks. A
                                    // bandwidth upgrade may complete after the first write.
                                    var buffer = ByteArray(if (link.fast) WIFI_CHUNK else 8192)
                                    var previous: ByteArray? = null
                                    while (offset < file.size) {
                                        if (link.fast && buffer.size < WIFI_CHUNK) buffer = ByteArray(WIFI_CHUNK)
                                        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), file.size - offset).toInt())
                                        if (n <= 0) throw TransferStopped()
                                        val packet = packet(file.payloadId, type, file.size, offset,
                                            if (n == buffer.size) buffer else buffer.copyOf(n), false, file.name, previous)
                                        link.write(packet)
                                        previous = packet
                                        offset += n
                                        sent += n
                                        progress.bytes(sent, intro.size, link.fast)
                                    }
                                    link.write(packet(file.payloadId, type, file.size, offset, byteArrayOf(), true, file.name))
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // Closing a blocked Bluetooth/TCP write can surface as a socket
            // error after the user has already cancelled the transfer.
            currentCoroutineContext().ensureActive()
            traceError(e)
            throw e
        } finally {
            busy.set(false)
        }
    }

    private companion object {
        const val WIFI_CHUNK = 512 * 1024
    }

    private fun traceError(e: Exception) = linkTrace {
        val line = e.stackTrace.firstOrNull { it.className.contains(".independent.") }
        "independent failed type=${e.javaClass.simpleName} at=${line?.fileName}:${line?.lineNumber}"
    }
}
