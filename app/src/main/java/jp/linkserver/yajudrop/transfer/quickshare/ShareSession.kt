package jp.linkserver.yajudrop.transfer.quickshare

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import com.google.android.gms.nearby.connection.*
import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.container.OpenINMU
import jp.linkserver.yajudrop.container.stage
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
) {
    var endpoint = endpoint
        private set

    var expectedTarget: String? = null
    private var callbackLink = false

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

    suspend fun send(directory: String, name: String, size: Long,
        names: Array<String> = emptyArray(), types: Array<String> = emptyArray(), message: Boolean = false, preview: String = "") {
        val pin = withTimeout(60_000) { invited.await() }
        pair()
        val original = names.isNotEmpty()
        require(names.size == types.size)
        val text = original && message && names.size == 1 && size in 1L..32_768L
        // Local paths are derived only from the staging index, never from a display name.
        val descriptors = withContext(Dispatchers.IO) {
            val list = mutableListOf<ShareFile>()
            val dir = workspace.quickDirectory(directory)
            if (!original) {
                require(name.isTransferPngName())
                val file = File(dir, "encoded.png")
                java.io.RandomAccessFile(file, "rw").use { it.setLength(size) }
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
        withTimeout(15_000) {
            write(ShareProtocol.introduction(descriptors.files, if (text) context.getString(R.string.message) else null, preview))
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
        events.approved(token)
        withTimeout(TRANSFER_IDLE_MS + encodingGraceMs(size)) { selected.await() }
        failure?.let { throw it }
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

    suspend fun receive(pin: String) {
        pair()
        val intro = try {
            withTimeout(15_000) {
                ShareProtocol.readIntroduction { read() }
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
        events.offer(token, endpoint, alias, expectedTarget.orEmpty(), pin, intro.files.map { it.name }.toTypedArray(),
            intro.files.map { it.mime }.toTypedArray(), intro.size, intro.originalNames.toTypedArray())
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
        if (intro.text) incomingText = intro.files.single()
        firstId = intro.files.first().payloadId
        ledger = FileLedger(intro)
        events.progress(token, 0, intro.size, quality)
        coroutineScope {
            val preview = launch(Dispatchers.IO) { probe(headerUri.await()) }
            val lock = context.bulkWifiLock(intro.size)
            try {
                write(ShareProtocol.response(ShareProtocol.ACCEPT))
                watch(intro)
            } finally {
                lock?.close()
                preview.cancel()
            }
        }
        val files = intro.files.map { incoming.getValue(it.payloadId) }
        withContext(Dispatchers.IO) {
            // Hash the scoped-storage stream while copying it. The private copy can
            // then be used as the input to OpenINMU without staging it a second time.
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
            if (OpenINMU.marked(prefix)) OpenINMU.peek(prefix.inputStream()).preset else null
        } catch (_: IOException) {
            return // Keep the neutral preview. Full validation will reject the damaged PNG.
        }
        if (preset != null) events.cover(token, preset)
        coverReported = true
    }

    private suspend fun pair() {
        withTimeout(15_000) {
            // Accept only the encrypted control channel. The application-level file offer
            // is a separate decision. Unexpected FILE or STREAM payloads are cancelled.
            client.acceptConnection(endpoint, callback).await()
            connected.await()
            linkTrace { "control connected" }
            // With reversed link roles, the initiator can still be processing the
            // connection result when the host gets SUCCESS. Its first key frame
            // proves the control channel is ready in both directions.
            if (!callbackLink) write(ShareProtocol.key())
            if (read() != ShareFrame.Key) throw PeerChanged()
            if (callbackLink) write(ShareProtocol.key())
            write(ShareProtocol.unpaired())
            if (read() != ShareFrame.Unpaired) throw PeerChanged()
            linkTrace { "control paired" }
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

    private suspend fun watch(incomingOffer: ShareFrame.Introduction? = null) {
        lastActivity = SystemClock.elapsedRealtime()
        while (!delivered.isCompleted) {
            withTimeoutOrNull(1500) { delivered.join() }
            if (delivered.isCompleted) break
            val idleLimit = incomingOffer?.idleLimitMs(checkNotNull(ledger).transferred) ?: TRANSFER_IDLE_MS
            if (SystemClock.elapsedRealtime() - lastActivity >= idleLimit) throw SocketTimeoutException()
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
                        val decoded = ShareProtocol.decode(bytes, context.getString(R.string.message_filename))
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
        if (terminal == null && ledger?.complete != true) abort(TransferStopped())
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
            if (ledger?.complete != true) client.cancelPayload(it.id)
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
