package jp.linkserver.yajudrop.transfer.quickshare

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import com.google.android.gms.nearby.connection.*
import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.container.OpenYjtp
import jp.linkserver.yajudrop.container.stage
import jp.linkserver.yajudrop.container.pump
import jp.linkserver.yajudrop.data.transferSpace
import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.tasks.await
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException

/** One encrypted connection, one explicit PIN decision, one file offer. Confined to Main. */
internal class ShareSession(
    private val context: Context,
    private val client: ConnectionsClient,
    val token: Long,
    endpoint: String,
    val alias: String,
    private val workspace: File,
    private val events: IQuickEvents,
    private val direct: Boolean = false,
) {
    var endpoint = endpoint
        private set

    var offerStarted = false
        private set
    var expectedTarget: String? = null
    private var callbackLink = false

    fun selectEndpoint(id: String) {
        check(!invited.isCompleted && !connected.isCompleted && !offerStarted)
        endpoint = id
    }

    fun acceptCallback(id: String, pin: String) {
        check(!invited.isCompleted)
        callbackLink = true
        endpoint = id
        invited.complete(pin)
    }

    val selected = CompletableDeferred<Unit>()
    val invited = CompletableDeferred<String>()
    val connected = CompletableDeferred<Unit>()
    val decision = CompletableDeferred<String?>()
    var quality = BandwidthInfo.Quality.UNKNOWN
    private val control = Channel<ShareFrame>(8)
    private val delivered = CompletableDeferred<Unit>()
    private val ended = CompletableDeferred<Unit>()
    private var failure: Exception? = null
    private var operation: Job? = null
    private var cancelRequested = false
    private var receivedOffer = false
    private var incomingText: ShareFile? = null
    private var ledger: FileLedger? = null
    private val outgoing = java.util.concurrent.CopyOnWriteArrayList<Payload>()
    private val incoming = mutableMapOf<Long, Payload>()
    private var firstId: Long? = null
    private val headerUri = CompletableDeferred<Uri>()
    private var coverReported = false
    private var lastActivity = 0L
    private var lastReport = 0L
    private var reportedBytes = 0L
    private var hostDirect: Boolean? = null
    private var negotiateChannels = false
    @Volatile private var bulkComplete = false
    private var closed = false
    private var terminal: Long? = null
    private val flushed = CompletableDeferred<Unit>()

    /** Cancel the actual operation as well as any waits, including a scoped-storage copy. */
    suspend fun execute(block: suspend ShareSession.() -> Unit) {
        try {
            coroutineScope {
                operation = coroutineContext.job
                block()
            }
            failure?.let { throw it }
        } catch (e: Exception) {
            // Only the child scope was cancelled. Give a locally requested CANCEL a bounded
            // opportunity to reach the other screen before dismantling the encrypted link.
            if (cancelRequested && connected.isCompleted && !ended.isCompleted && terminal == null) {
                runCatching { terminal(ShareProtocol.cancel()) }
            }
            throw failure ?: e
        } finally {
            operation = null
        }
    }

    suspend fun send(directory: String, name: String, size: Long, trial: Boolean = false, allowDirect: Boolean = false,
        names: Array<String> = emptyArray(), types: Array<String> = emptyArray(), message: Boolean = false) {
        val pin = withTimeout(if (trial) 6_000L else 60_000L) { invited.await() }
        if (direct && !trial) withTimeout(4_000) { pair(sender = true, allowDirect = allowDirect) }
        else pair(sender = true, allowDirect = allowDirect)
        if (trial) {
            val packet = LinkSample.packet()
            val ack = ShareFrame.Sample(LinkSample.id(packet), true)
            val start = System.nanoTime()
            withTimeout(2_000) {
                write(packet)
                if (read() != ack) throw PeerChanged()
            }
            events.measured(token, (System.nanoTime() - start).coerceAtLeast(1))
            withTimeout(8_000) { selected.await() }
        }
        val original = names.isNotEmpty()
        require(names.size == types.size && (!original || !direct && !trial))
        val text = original && message && names.size == 1 && size in 1L..32_768L
        // Local paths are derived only from the staging index, never from a display name.
        val descriptors = withContext(Dispatchers.IO) {
            val list = mutableListOf<ShareFile>()
            val dir = workspace.quickDirectory(directory)
            if (!original) {
                require(name.isTransferPngName())
                val file = File(dir, "encoded.png")
                if (!trial) java.io.RandomAccessFile(file, "rw").use { it.setLength(size) }
                require(file.isFile && file.length() == size)
                val payload = Payload.fromFile(file)
                outgoing += payload
                list += ShareFile(payload.id, name, size, "image/png")
            } else {
                for (i in names.indices) {
                    val file = File(dir, "source-$i")
                    require(file.isFile && (!text || file.length() == size))
                    val payload = if (text) Payload.fromBytes(file.readBytes()) else Payload.fromFile(file)
                    outgoing += payload
                    list += ShareFile(payload.id, names[i], file.length(), types[i])
                }
            }
            ShareFrame.Introduction(list).also { require(it.size == size) }
        }
        offerStarted = true
        withTimeout(if (direct) 3_000L else 15_000L) {
            write(ShareProtocol.introduction(descriptors.files, if (text) context.getString(R.string.message) else null))
        }
        linkTrace { "confirmation sender" }
        events.confirm(token, pin)
        withTimeout(60_000) {
            coroutineScope {
                val response = async {
                    val reply = read() as? ShareFrame.Response ?: throw TransferStopped()
                    when (reply.status) {
                        ShareProtocol.ACCEPT -> Unit
                        ShareProtocol.REJECT -> throw Rejected()
                        ShareProtocol.NO_SPACE -> throw NoSpace()
                        ShareProtocol.TIMEOUT -> throw SocketTimeoutException()
                        ShareProtocol.UNSUPPORTED -> throw UnsupportedShare()
                        else -> throw TransferStopped()
                    }
                }
                if (decision.await() == null) {
                    terminal(ShareProtocol.cancel())
                    throw Rejected()
                }
                write(ShareProtocol.response(ShareProtocol.ACCEPT))
                response.await()
            }
        }
        failure?.let { throw it }
        if (!trial) {
            events.approved(token)
            withTimeout(120_000 + encodingGraceMs(size)) { selected.await() }
            failure?.let { throw it }
        }
        if (!original && hostDirect != null && size >= DirectLink.MIN_SIZE) {
            val meta = descriptors.files.single()
            val file = File(workspace.quickDirectory(directory), "encoded.png")
            if (tryDirect(meta, file, sending = true)) return
            // Do not race a FILE against the receiver re-arming its ledger.
            if (withTimeout(8000) { read() } != ShareFrame.Response(ShareProtocol.ACCEPT)) throw TransferStopped()
        }
        val files = FileLedger(descriptors)
        outgoing.forEach { files.file(it.id) }
        ledger = files
        events.progress(token, 0, files.total, quality)
        linkTrace { "file transport" }
        write(ShareProtocol.startTransfer())
        for (payload in outgoing) {
            withTimeout(15_000) { client.sendPayload(endpoint, payload).await() }
        }
        watch()
        // Allow the remote device to close first, so its final packet is not lost.
        withTimeoutOrNull(5_000) { ended.await() }
    }

    // Limit the performance lock to bulk reception on platforms that still
    // implement it. From API 34 this mode becomes a low-latency lock instead.
    @Suppress("DEPRECATION")
    private fun receptionLock(bytes: Long): WifiManager.WifiLock? {
        if (bytes < 8L * 1024 * 1024 || Build.VERSION.SDK_INT >= 34) return null
        return try {
            context.applicationContext.getSystemService(WifiManager::class.java)
                ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "YajuDrop:receive")
                ?.apply { acquire() }
        } catch (_: SecurityException) {
            null // The radio may still be usable without the optional lock.
        } catch (_: UnsupportedOperationException) {
            null
        } catch (_: IllegalStateException) {
            null
        }
    }

    suspend fun receive(pin: String) {
        pair()
        val intro = try {
            withTimeout(15_000) {
                var first = true
                ShareProtocol.readIntroduction {
                    val frame = read()
                    val allowProbe = first
                    first = false
                    if (allowProbe && frame is ShareFrame.Sample && !frame.ack) {
                        write(LinkSample.ack(frame.id))
                        read()
                    } else frame
                }
            }
        } catch (e: UnsupportedShare) {
            terminal(ShareProtocol.response(ShareProtocol.UNSUPPORTED))
            throw e
        }
        suspend fun free() = withContext(Dispatchers.IO) {
            // Play services' temporary FILE and the app-private copy coexist.
            intro.size <= workspace.transferSpace() / 2
        }
        if (!free()) {
            terminal(ShareProtocol.response(ShareProtocol.NO_SPACE))
            throw NoSpace()
        }
        linkTrace { "confirmation receiver" }
        events.offer(token, endpoint, alias, pin, intro.files.map { it.name }.toTypedArray(),
            intro.files.map { it.mime }.toTypedArray(), intro.size)
        val directory = try {
            withTimeout(60_000) { decision.await() }
        } catch (e: TimeoutCancellationException) {
            terminal(ShareProtocol.response(ShareProtocol.TIMEOUT))
            throw e
        }
        if (directory == null) {
            terminal(ShareProtocol.response(ShareProtocol.REJECT))
            throw Rejected()
        }
        if (!free()) {
            terminal(ShareProtocol.response(ShareProtocol.NO_SPACE))
            throw NoSpace()
        }
        val dir = withContext(Dispatchers.IO) { workspace.quickDirectory(directory) }
        val bulk = hostDirect != null && intro.files.size == 1 && intro.size >= DirectLink.MIN_SIZE
        if (intro.text) incomingText = intro.files.single()
        firstId = intro.files.first().payloadId
        if (!bulk) ledger = FileLedger(intro)
        events.progress(token, 0, intro.size, quality)
        coroutineScope {
            val preview = launch(Dispatchers.IO) { probe(headerUri.await()) }
            val lock = receptionLock(intro.size)
            try {
                write(ShareProtocol.response(ShareProtocol.ACCEPT))
                if (bulk) {
                    val reply = withTimeout(65000) { read() }
                    if (reply != ShareFrame.Response(ShareProtocol.ACCEPT)) throw Rejected()
                    if (tryDirect(intro.files.single(), dir.quickFile(0), sending = false)) return@coroutineScope
                    ledger = FileLedger(intro)
                    write(ShareProtocol.response(ShareProtocol.ACCEPT))
                }
                watch()
            } finally {
                lock?.release()
                preview.cancel()
            }
        }
        if (bulkComplete) return
        val files = intro.files.map { incoming.getValue(it.payloadId) }
        withContext(Dispatchers.IO) {
            // Hash the scoped-storage stream while copying it. The private copy can
            // then be used as the input to OpenYJTP without staging it a second time.
            var copied = 0L
            var reported = SystemClock.elapsedRealtime()
            intro.files.forEachIndexed { index, meta ->
                ensureActive()
                val input = if (intro.text) {
                    val bytes = files[index].asBytes() ?: throw TransferStopped()
                    bytes.decodeToString(throwOnInvalidSequence = true)
                    bytes.inputStream()
                } else {
                    val source = files[index].asFile() ?: throw TransferStopped()
                    source.asUri()?.let(context.contentResolver::openInputStream)
                        ?: ParcelFileDescriptor.AutoCloseInputStream(source.asParcelFileDescriptor())
                }
                val part = input.buffered().use { stream ->
                    if (index == 0) {
                        // Small FILEs can jump straight to SUCCESS. Identify the first
                        // file on the same handle we stage, before starting the landing.
                        if (!coverReported) {
                            val prefix = ByteArray(minOf(meta.size, PROBE_BYTES.toLong()).toInt())
                            stream.mark(PROBE_BYTES)
                            DataInputStream(stream).readFully(prefix)
                            stream.reset()
                            reportCover(prefix)
                        }
                        events.verifying(token, 0, intro.size)
                    }
                    stream.stage(dir.quickFile(index), meta.name, meta.mime, meta.size) { written ->
                        ensureActive()
                        val now = SystemClock.elapsedRealtime()
                        if (now - reported >= 70) {
                            events.verifying(token, copied + written, intro.size)
                            reported = now
                        }
                    }
                }
                val entry = part.entry
                if (entry.size != meta.size) throw TransferStopped()
                copied += entry.size
                events.staged(token, index, entry.size, entry.sha256, entry.crc)
            }
            events.verifying(token, copied, intro.size)
        }
        failure?.let { throw it }
    }

    // This is an optional hint only. Android may keep a FILE private until SUCCESS.
    // Read at most the signature, IHDR and first record from a separate read-only handle.
    // Never decode an image, publish content or advance the transport's file offset here.
    private suspend fun probe(uri: Uri) {
        val prefix = ByteArray(PROBE_BYTES)
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { fd ->
                if (fd.statSize < prefix.size) return
                if (Os.pread(fd.fileDescriptor, prefix, 0, prefix.size, 0L) != prefix.size) return
            } ?: return
        } catch (_: Exception) {
            return // Scoped storage may not allow a second read while receiving.
        }
        if (prefix.all { it == 0.toByte() }) return // Preallocated, not written yet.
        withContext(Dispatchers.Main.immediate) {
            if (!closed && failure == null) reportCover(prefix)
        }
    }

    private fun reportCover(prefix: ByteArray) {
        val preset = try {
            if (OpenYjtp.marked(prefix)) OpenYjtp.peek(prefix.inputStream()).preset else null
        } catch (_: IOException) {
            return // Keep the neutral preview. Full validation will reject the damaged PNG.
        }
        if (preset != null) events.cover(token, preset)
        coverReported = true
    }

    private suspend fun tryDirect(meta: ShareFile, file: File, sending: Boolean): Boolean {
        val host = hostDirect ?: return false
        if (meta.size < DirectLink.MIN_SIZE) return false
        linkTrace { "channel selection host=$host" }
        return DirectLink(context, ::write, ::read).open(host, negotiateChannels) { socket, activity ->
            val job = currentCoroutineContext().job
            var last = 0L
            var first = true
            fun progress(bytes: Long) {
                job.ensureActive()
                if (first && bytes > 0) {
                    first = false
                    linkTrace { "first data sending=$sending" }
                }
                val now = SystemClock.elapsedRealtime()
                if (now - last >= 50 || bytes == meta.size) {
                    activity()
                    events.progress(token, bytes, meta.size, BandwidthInfo.Quality.HIGH)
                    last = now
                }
            }
            progress(0)
            val input = DataInputStream(socket.inputStream.buffered(131072))
            val output = socket.outputStream.buffered(131072)
            if (sending) {
                val sent = file.inputStream().use { source ->
                    source.pump(meta.size) { data, n, total ->
                        output.write(data, 0, n)
                        progress(total)
                    }
                }
                if (sent != meta.size) throw TransferStopped()
                output.flush()
                if (input.read() != 1) throw TransferStopped()
                bulkComplete = true
                output.write(1)
                output.flush()
                // flush() can return before the last ACK leaves the Wi-Fi interface.
                // Keep the group alive until the receiver closes its TLS stream.
                // The receiver already acknowledged the fully staged file above.
                socket.soTimeout = 1500
                try {
                    if (input.read() != -1) throw PeerChanged()
                } catch (_: SocketTimeoutException) {
                    linkTrace { "peer close timeout after ACK" }
                } catch (_: java.net.SocketException) {
                    linkTrace { "peer disconnected after ACK" }
                }
                job.ensureActive()
            } else {
                val prefix = ByteArray(PROBE_BYTES)
                input.mark(PROBE_BYTES)
                input.readFully(prefix)
                input.reset()
                reportCover(prefix)
                // Read exactly the descriptor length, leaving the final ACK on the socket.
                val bounded = object : java.io.FilterInputStream(input) {
                    var left = meta.size
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (left == 0L) return -1
                        val n = super.read(b, off, minOf(left, len.toLong()).toInt())
                        if (n < 0) throw TransferStopped()
                        left -= n
                        return n
                    }
                }
                val entry = bounded.stage(file, meta.name, meta.mime, meta.size, ::progress).entry
                if (entry.size != meta.size) throw TransferStopped()
                events.staged(token, 0, entry.size, entry.sha256, entry.crc)
                bulkComplete = true
                output.write(1)
                output.flush()
                if (input.read() != 1) throw TransferStopped()
            }
        }
    }

    private suspend fun pair(sender: Boolean = false, allowDirect: Boolean = true) {
        withTimeout(15_000) {
            // Accept only the encrypted control channel. The application-level file offer
            // is a separate decision. Unexpected FILE or STREAM payloads are cancelled.
            client.acceptConnection(endpoint, callback).await()
            connected.await()
            linkTrace { "control connected" }
            // With reversed link roles, the initiator can still be processing the
            // connection result when the host gets SUCCESS. Its first key frame
            // proves the control channel is ready in both directions.
            val local = if (direct && allowDirect) DirectLink.capability(context) else null
            val channels = local?.channels == true
            if (!callbackLink) write(ShareProtocol.key(local?.onFiveGhz, channels))
            when (val key = read()) {
                is ShareFrame.DirectKey -> if (local != null) {
                    hostDirect = DirectOffer.host(sender, local.onFiveGhz, key.onFiveGhz)
                    negotiateChannels = channels && key.channels
                }
                ShareFrame.Key -> Unit
                else -> throw PeerChanged()
            }
            if (callbackLink) write(ShareProtocol.key(local?.onFiveGhz, channels))
            write(ShareProtocol.unpaired())
            if (read() != ShareFrame.Unpaired) throw PeerChanged()
            linkTrace { "control paired bulk=${hostDirect != null} channelExchange=$negotiateChannels" }
        }
    }

    private suspend fun write(bytes: ByteArray) {
        failure?.let { throw it }
        withTimeout(15_000) { client.sendPayload(endpoint, Payload.fromBytes(bytes)).await() }
    }

    private suspend fun terminal(bytes: ByteArray) {
        if (closed || ended.isCompleted || terminal != null) return
        val payload = Payload.fromBytes(bytes)
        terminal = payload.id
        withTimeoutOrNull(2_000) {
            client.sendPayload(endpoint, payload).await()
            flushed.await()
            delay(200)
        }
    }

    private suspend fun read(): ShareFrame {
        failure?.let { throw it }
        return control.receive()
    }

    private suspend fun watch() {
        lastActivity = SystemClock.elapsedRealtime()
        while (!delivered.isCompleted) {
            withTimeoutOrNull(1500) { delivered.join() }
            if (delivered.isCompleted) break
            if (SystemClock.elapsedRealtime() - lastActivity >= TRANSFER_IDLE_MS) throw SocketTimeoutException()
            // A burst may stop just before the next UI sample during a Wi-Fi
            // handover. Flush only real bytes the previous report did not include.
            report()
        }
        delivered.await()
    }

    private fun report() {
        val files = ledger ?: return
        val now = SystemClock.elapsedRealtime()
        val complete = files.complete
        if (complete || files.transferred > reportedBytes && now - lastReport >= 70) {
            events.progress(token, files.transferred, files.total, quality)
            lastReport = now
            reportedBytes = files.transferred
        }
        if (complete) delivered.complete(Unit)
    }

    private val callback = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, payload: Payload) {
            if (closed || failure != null || id != endpoint) {
                discard(payload)
                return
            }
            try {
                when (payload.type) {
                    Payload.Type.BYTES -> {
                        val bytes = payload.asBytes() ?: throw TransferStopped()
                        if (incomingText?.payloadId == payload.id) {
                            val files = ledger ?: throw TransferStopped()
                            if (bytes.size.toLong() != files.total) throw TransferStopped()
                            files.file(payload.id)
                            incoming[payload.id] = payload
                            report()
                            return
                        }
                        val decoded = when {
                            direct && DirectOffer.matches(bytes) -> ShareFrame.DirectControl(bytes)
                            direct && LinkSample.isRequest(bytes) -> ShareFrame.Sample(LinkSample.id(bytes), false)
                            direct && LinkSample.isAck(bytes) -> ShareFrame.Sample(LinkSample.ackId(bytes), true)
                            else -> ShareProtocol.decode(bytes, context.getString(R.string.message_filename))
                        }
                        when (val frame = decoded) {
                            ShareFrame.Cancel -> abort(TransferStopped())
                            ShareFrame.Other -> Unit
                            else -> {
                                if (frame is ShareFrame.Introduction || frame == ShareFrame.UnsupportedOffer) {
                                    if (receivedOffer || outgoing.isNotEmpty()) throw TransferStopped()
                                    receivedOffer = true
                                }
                                if (!control.trySend(frame).isSuccess) throw TransferStopped()
                            }
                        }
                    }
                    Payload.Type.FILE -> {
                        val files = ledger ?: throw TransferStopped()
                        if (incomingText != null || outgoing.isNotEmpty()) throw TransferStopped()
                        files.file(payload.id)
                        incoming[payload.id] = payload
                        report()
                    }
                    else -> throw TransferStopped()
                }
            } catch (e: Exception) {
                if (incoming[payload.id] !== payload) discard(payload)
                abort(e)
            }
        }

        override fun onPayloadTransferUpdate(id: String, update: PayloadTransferUpdate) {
            if (closed || id != endpoint) return
            val pid = update.payloadId
            val ok = update.status == PayloadTransferUpdate.Status.SUCCESS
            if (pid == terminal && ok) flushed.complete(Unit)
            if (update.status == PayloadTransferUpdate.Status.FAILURE ||
                update.status == PayloadTransferUpdate.Status.CANCELED) {
                abort(TransferStopped())
                return
            }
            val files = ledger ?: return
            if (pid !in files) return
            try {
                val before = files.transferred
                files.update(pid, update.bytesTransferred, update.totalBytes, ok)
                if (before < files.transferred || ok) lastActivity = SystemClock.elapsedRealtime()
                if (pid == firstId && !headerUri.isCompleted && update.bytesTransferred >= PROBE_BYTES && !ok) {
                    incoming[pid]?.asFile()?.asUri()?.let { headerUri.complete(it) }
                }
                report()
            } catch (e: Exception) {
                abort(e)
            }
        }
    }

    fun disconnected() {
        ended.complete(Unit)
        if (!bulkComplete && terminal == null && ledger?.complete != true) abort(TransferStopped())
    }

    fun abort(error: Exception, cancel: Boolean = false) {
        if (failure != null || closed) return
        cancelRequested = cancel
        failure = error
        operation?.cancel()
    }

    private fun discard(payload: Payload) {
        if (payload.type != Payload.Type.BYTES) client.cancelPayload(payload.id)
        payload.releaseReceived(context)
    }

    fun release() {
        if (closed) return
        closed = true
        control.close()
        outgoing.forEach {
            if (!bulkComplete && ledger?.complete != true) client.cancelPayload(it.id)
            runCatching { it.close() }
        }
        incoming.values.forEach { file ->
            if (ledger?.complete != true) client.cancelPayload(file.id)
            file.releaseReceived(context)
        }
        if (!ended.isCompleted) client.disconnectFromEndpoint(endpoint)
    }

    private companion object {
        const val PROBE_BYTES = 256
    }
}
