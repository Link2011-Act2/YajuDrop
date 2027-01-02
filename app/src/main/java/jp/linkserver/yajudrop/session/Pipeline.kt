package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.R
import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import jp.linkserver.yajudrop.container.*
import jp.linkserver.yajudrop.data.*
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.lan.LanTransport
import jp.linkserver.yajudrop.transfer.quickshare.OpenYjtnpTransport
import jp.linkserver.yajudrop.transfer.quickshare.linkTrace
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.*
import java.util.UUID

internal class Pipeline(
    private val context: Context,
    private val storage: Storage,
    private val prefs: Preferences,
    private val frame: MutableStateFlow<Frame?>,
    private val request: Request,
    private val hub: NetworkHub,
    private val requestPin: suspend (String, Boolean) -> String,
    private val commit: () -> Unit,
) : TransferEvents {
    private val meter = Meter(frame)
    private val previews = Previews(context) { job.ensureActive() }
    private val options = prefs.options.value
    private val motion = !options.reduced && android.animation.ValueAnimator.areAnimatorsEnabled()
    private val dir = File(storage.work, UUID.randomUUID().toString())
    private val receivedPngs = mutableListOf<Output>()
    private lateinit var job: Job
    private var originalOnWire = false
    private val progress: Progress = { n, total ->
        job.ensureActive()
        meter.progress(n, total)
    }

    override fun link(info: TransferLink) {
        if (!options.developerMode) return
        frame.update { if (job.isActive) it?.copy(transferLink = info) else it }
    }

    override fun bytes(done: Long, total: Long, highBandwidth: Boolean?) {
        if (!job.isActive) return
        if (frame.value?.phase?.connecting == true) meter.phase(Phase.TRANSFER)
        if (frame.value?.phase == Phase.TRANSFER) meter.progress(done, total, highBandwidth)
    }

    override fun verifying(done: Long, total: Long) {
        if (job.isActive) meter.verifying(done, total, motion)
    }

    override fun preset(id: String) {
        val preset = Preset.find(id) ?: return
        val cover = preset.image(context)
        frame.update { if (job.isActive && it?.phase in listOf(Phase.TRANSFER, Phase.CONNECT)) it?.copy(cover = cover) else it }
    }

    override suspend fun confirm(alias: String, digits: String): Boolean {
        // Selecting the destination authorizes this side. The transport still waits for the receiver.
        if (!job.isActive || request.action != Action.SEND || frame.value?.phase != Phase.CONNECT) return false
        meter.phase(Phase.APPROVAL) { it.copy(pairingCode = digits, comparingRoutes = false) }
        return job.isActive
    }
    override suspend fun pin(alias: String, incorrect: Boolean) = requestPin(alias, incorrect)

    override fun verification(code: String) {
        frame.update { if (job.isActive && it?.phase == Phase.APPROVAL) it.copy(verification = code) else it }
    }

    override fun items(first: String, count: Int) {
        if (!job.isActive) return
        frame.update { it?.copy(title = first.displayFileName(), count = count) }
    }

    private suspend fun settle(minimum: Long) {
        meter.finish()
        if (motion) {
            delay((minimum - (SystemClock.elapsedRealtime() - frame.value!!.started)).coerceAtLeast(0))
            delay(LANDING_MS)
        }
    }

    suspend fun execute(beforeDone: () -> Unit = {}) {
        job = currentCoroutineContext().job
        check(dir.mkdirs())
        try {
            val outputs = when (request.action) {
                Action.SEND, Action.ENCODE -> outgoing()
                Action.EXTRACT -> {
                    val input = storage.stage(request.sources, dir, progress).single()
                    restore(listOf(input))
                }
                Action.RECEIVE -> incoming()
            }
            // Publish optional received containers in the same batch as the originals.
            val all = outputs + receivedPngs
            val saved = if (all.isEmpty()) emptyList() else {
                meter.phase(Phase.SAVE)
                storage.save(all, progress) {
                    commit()
                    meter.phase(Phase.COMMIT)
                }
            }
            val visible = saved.take(outputs.size)
            if (visible.isNotEmpty() && request.action in listOf(Action.RECEIVE, Action.EXTRACT)) {
                frame.update { it?.copy(title = visible.first().name) }
            }
            val current = frame.value!!
            if (options.history) prefs.record(Record(System.currentTimeMillis(), request.action,
                current.title, current.count, current.peer, current.route, visible, originalOnWire))
            // Temporary large-file cleanup can outlive the visible transfer.
            // A restart after DONE must not report an interrupted send.
            beforeDone()
            meter.phase(Phase.DONE) { it.copy(saved = visible, encodedCopies = saved.drop(outputs.size)) }
        } finally {
            dir.deleteRecursively()
        }
    }

    private suspend fun outgoing(): List<Output> {
        val parts = storage.stage(request.sources, dir, progress)
        val preview = request.preview ?: previews.parts(parts)
        if (request.action == Action.ENCODE) return listOf(encode(parts, preview))
        val peer = checkNotNull(request.peer)
        val pasted = request.sources.singleOrNull()?.pastedText != null
        if (peer.sendOriginals(options.plainExternal)) {
            originalOnWire = true
            meter.phase(if (peer.route == Route.LAN) Phase.APPROVAL else Phase.CONNECT) {
                it.copy(original = preview, outgoingCover = null)
            }
            val first = parts.first()
            val raw = Outgoing(first.file, first.entry.name, encodedSize = parts.sumOf { it.entry.size },
                originals = parts, message = pasted)
            (hub.connection(peer.route) ?: throw TransferStopped()).send(peer, raw, this)
            commit()
            settle(0)
            return emptyList()
        }
        val wrapped = if (pasted && parts.single().entry.size <= CLIP_LIMIT) {
            val part = parts.single()
            listOf(part.copy(entry = part.entry.copy(mime = CLIP_MIME)))
        } else parts
        val png = Output(File(dir, "encoded.png"), pngName(), "image/png", true)
        meter.phase(Phase.CONNECT) { it.copy(original = preview) }
        val base = request.preset.png(context).use { it.readBytes() } // bounded built-in cover only
        val size = OpenINMU.encodedSize(base.size.toLong(), request.preset.id, wrapped)
        val payload = Outgoing(png.file, png.name, encodedSize = size,
            originalNames = if (pasted) emptyList() else wrapped.map { it.entry.name }) {
            linkTrace { "approved encoding start" }
            encode(wrapped, preview, png, base)
            linkTrace { "encoding ready" }
            meter.phase(Phase.CONNECT)
        }
        val transport = hub.connection(peer.route)
        fun route(value: Route, sample: Long?, reason: String) {
            linkTrace { "route selected=$value reason=$reason lanNs=$sample" }
            meter.phase(if (value == Route.LAN) Phase.APPROVAL else Phase.CONNECT) {
                it.copy(route = value, comparingRoutes = request.automaticLan && value == Route.LAN,
                    lanSampleNanos = sample)
            }
        }
        val nearby = options.automatic && transport is OpenYjtnpTransport && peer.direct && peer.discoveryId.isNotEmpty()
        val preferLan = (request.automaticLan || nearby) && hub.highBandLan()
        // A BLE advertisement can be tapped before multicast discovery finishes.
        // Only switch to a unique fingerprint-pinned peer in the same session.
        val lanPeer = when {
            request.automaticLan -> peer
            nearby && preferLan -> hub.awaitLan(peer)
            else -> null
        }
        if (lanPeer != null) {
            val lan = hub.connection(Route.LAN) as? LanTransport
            if (nearby) withContext(Dispatchers.Main.immediate) { hub.protectTransfer(Route.LAN) }
            autoSend(size, lanPeer.canCompare,
                sampleLan = {
                    linkTrace { "LAN probe start" }
                    (lan ?: throw LinkUnavailable()).sample(lanPeer, !preferLan && size >= 8L * MIB && hub.alternative(lanPeer) != null)
                },
                sendLan = { started ->
                    (lan ?: throw LinkUnavailable()).sendGuarded(lanPeer, payload, this) {
                        started()
                        frame.update { it?.copy(comparingRoutes = false) }
                        hub.endTransferScan()
                    }
                },
                findRadio = { if (nearby) peer else hub.awaitNearby(lanPeer) },
                sendRadio = { other, trial ->
                    val radio = hub.connection(Route.NEARBY) as? OpenYjtnpTransport ?: throw LinkUnavailable()
                    radio.send(other, payload, this, trial)
                },
                selected = { value, sample, reason ->
                    if (value == Route.NEARBY) hub.endTransferScan()
                    route(value, sample, reason)
                },
                hasRadio = { hub.alternative(lanPeer) != null },
                preferLan = preferLan,
                trace = { message -> linkTrace { message } },
                // Both routes encode after approval. Direct opens in parallel with
                // the PNG animation, so charge only the part that can outlast it.
                overlap = if (motion) (MORPH_MS + 2 * LANDING_MS) / 1000.0 else 0.0)
        } else if (options.automatic && transport is OpenYjtnpTransport && peer.direct && peer.discoveryId.isNotEmpty()) {
            route(peer.route, null, "nearby first")
            nearbyFirst({ trial -> transport.send(peer, payload, this, trial) }) {
                val other = hub.awaitLan(peer) ?: return@nearbyFirst false
                val lan = hub.connection(Route.LAN) as? LanTransport ?: return@nearbyFirst false
                // Verify the certificate and current session before sending any file metadata.
                val check = withTimeoutOrNull(1500) { lan.sample(other, false) } ?: return@nearbyFirst false
                check.release()
                withContext(Dispatchers.Main.immediate) { hub.protectTransfer(Route.LAN) }
                route(Route.LAN, check.nanos, "BLE socket unavailable, LAN verified")
                lan.send(other, payload, this)
                true
            }
        } else {
            route(peer.route, null, "single route")
            (transport ?: throw TransferStopped()).send(peer, payload, this)
        }
        commit()
        settle(0)
        return emptyList()
    }

    private suspend fun encode(parts: List<Part>, preview: FilePreview,
        output: Output = Output(File(dir, "encoded.png"), pngName(), "image/png", true), coverPng: ByteArray? = null): Output {
        val preset = request.preset
        val file = output.file
        storage.checkSpace(parts.sumOf { it.entry.size })
        val base = preset.image(context)
        meter.phase(Phase.ENCODE) {
            it.copy(original = preview, cover = base, title = parts.first().entry.name.displayFileName(), count = parts.size)
        }
        file.outputStream().buffered(BLOCK).use { out ->
            (coverPng?.inputStream() ?: preset.png(context)).use { OpenINMU.encode(it, preset.id, parts, out, progress) }
        }
        parts.forEach { it.file.delete() }
        showPng(file)
        return output
    }

    private suspend fun showPng(file: File) {
        settle(MORPH_MS)
        val actual = previews.actual(file)
        meter.phase(Phase.READY) { it.copy(cover = actual) }
        if (motion) delay(LANDING_MS)
    }

    private fun pngName() = "YajuDrop-${UUID.randomUUID().toString().take(8)}.png"

    private suspend fun incoming(): List<Output> {
        val offer = request.incoming!!
        offer.size?.let(storage::checkSpace)
        meter.phase(Phase.CONNECT)
        val files = offer.receive(dir, this)
        if (frame.value?.phase != Phase.READ) {
            settle(0)
            meter.phase(Phase.VERIFY)
        }
        return restore(files)
    }

    private suspend fun restore(files: List<Part>): List<Output> {
        var firstCover: Bitmap? = null
        val restored = resolveInputs(files, request.action, { job.ensureActive() }, { originalOnWire = true }) { i, input, remaining ->
            val file = input.file
            val actual = try { previews.actual(file) } catch (_: Exception) { throw InvalidContainer() }
            if (firstCover == null) firstCover = actual
            val entries = file.inputStream().buffered().use(OpenINMU::peekEntries)
            // A bundle temporarily holds both the STORED archive and its extracted files.
            // Its manifest cannot legitimately describe more content than the PNG contains.
            val content = entries.sumOf { it.size }
            if (content > file.length()) throw InvalidContainer()
            storage.checkSpace(if (entries.size > 1) 2 * content else content)
            if (entries.size > remaining) throw InvalidContainer()
            meter.phase(Phase.VERIFY) {
                it.copy(cover = actual, title = entries.first().name.displayFileName(), count = entries.size)
            }
            val parts = file.inputStream().buffered(BLOCK).use {
                OpenINMU.decode(it, File(dir, "out-$i"), progress) { bytes, total ->
                    if (frame.value?.phase != Phase.EXPAND) meter.phase(Phase.EXPAND)
                    progress(bytes, total)
                }
            }
            if (request.action == Action.RECEIVE && options.saveReceivedPng) {
                val name = input.entry.name.displayFileName()
                receivedPngs += Output(file, if (name.endsWith(".png", true)) name else "$name.png",
                    "image/png", true, expectedSha256 = input.entry.sha256)
            } else file.delete()
            parts
        }
        val advertised = request.incoming?.originalNames.orEmpty()
        if (advertised.isNotEmpty() && (firstCover == null || advertised != restored.map { it.entry.name })) {
            throw InvalidContainer()
        }
        val preview = previews.parts(restored)
        val decoded = firstCover != null
        meter.phase(if (decoded) Phase.DECODE else Phase.VERIFY) {
            it.copy(original = preview, cover = firstCover, title = restored.first().entry.name.displayFileName(),
                count = restored.size)
        }
        // A plain transfer is checked while writing pending downloads, without a second disk pass.
        if (decoded) verifyDecoded(restored)
        val message = restored.singleOrNull()?.takeIf { it.entry.mime == CLIP_MIME &&
            it.entry.size in 1L..CLIP_LIMIT.toLong() && request.action == Action.RECEIVE }
        if (message != null) {
            // A clipboard message has no file to publish. Keep it out of shared storage.
            receivedPngs.clear()
            if (message.file.length() != message.entry.size) throw InvalidContainer()
            val bytes = message.file.readBytes()
            if (!sha().digest(bytes).contentEquals(message.entry.sha256)) throw InvalidContainer()
            val text = bytes.decodeToString(throwOnInvalidSequence = true)
            frame.update { it?.copy(title = context.getString(R.string.message), messageText = text) }
            return emptyList()
        }
        return restored.map { Output(it.file, it.entry.name,
            if (it.entry.mime == CLIP_MIME) "text/plain" else it.entry.mime, false,
            expectedSha256 = if (decoded) null else it.entry.sha256) }
    }

    private suspend fun verifyDecoded(restored: List<Part>) {
        val total = restored.sumOf { it.entry.size }
        var done = 0L
        restored.forEach { (file, entry) ->
            val digest = sha()
            file.inputStream().use { source ->
                source.pump(entry.size) { b, n, _ ->
                    digest.update(b, 0, n)
                    done += n
                    progress(done, total)
                }
            }
            if (!digest.digest().contentEquals(entry.sha256)) throw InvalidContainer()
        }
        settle(MORPH_MS)
    }
}

/** Expand only marked files in place, preserving order and applying one file limit to the whole batch. */
internal inline fun resolveInputs(
    files: List<Part>,
    action: Action,
    checkActive: () -> Unit,
    onOrdinary: () -> Unit,
    extract: (index: Int, input: Part, remaining: Int) -> List<Part>,
): List<Part> {
    if (files.size !in 1..MAX_FILES) throw InvalidContainer()
    val restored = mutableListOf<Part>()
    files.forEachIndexed { i, part ->
        checkActive()
        val remaining = MAX_FILES - restored.size
        if (remaining <= 0) throw InvalidContainer()
        if (action == Action.RECEIVE && !part.file.inputStream().buffered().use(OpenINMU::marked)) {
            restored += part
            onOrdinary()
        } else {
            val parts = extract(i, part, remaining)
            if (parts.size !in 1..remaining) throw InvalidContainer()
            restored.addAll(parts)
        }
    }
    return restored
}
