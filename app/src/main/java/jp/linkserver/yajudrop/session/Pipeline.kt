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
    private val previews = Previews(context)
    private val options = prefs.options.value
    private val motion = !options.reduced && android.animation.ValueAnimator.areAnimatorsEnabled()
    private val dir = File(storage.work, UUID.randomUUID().toString())
    private val retained = mutableListOf<Output>()
    private lateinit var job: Job
    private var originalOnWire = false
    private val progress: Progress = { n, total ->
        job.ensureActive()
        meter.progress(n, total)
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

    override fun useLocalCover() = preset(request.preset.id)

    override suspend fun confirm(alias: String, digits: String): Boolean {
        // Selecting the destination authorizes this side. The transport still waits for the receiver.
        if (!job.isActive || request.action != Action.SEND || frame.value?.phase != Phase.CONNECT) return false
        meter.phase(Phase.APPROVAL) { it.copy(pairingCode = digits) }
        return job.isActive
    }
    override suspend fun pin(alias: String, incorrect: Boolean) = requestPin(alias, incorrect)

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

    suspend fun execute() {
        job = currentCoroutineContext().job
        check(dir.mkdirs())
        try {
            val outputs = when (request.action) {
                Action.SEND, Action.ENCODE -> outgoing()
                Action.EXTRACT -> {
                    val input = storage.stage(request.sources, dir, progress).single()
                    restore(listOf(input.file))
                }
                Action.RECEIVE -> incoming()
            }
            // Both the staged originals and any retained containers still occupy space.
            // Drop only optional, app-private copies before publishing if the pair cannot fit.
            if (request.action == Action.RECEIVE && retained.isNotEmpty() &&
                (outputs + retained).sumOf { it.file.length() } > storage.work.transferSpace()) {
                retained.forEach { it.file.delete() }
                retained.clear()
                frame.update { it?.copy(note = context.getString(R.string.png_skipped_no_space)) }
            }
            val all = outputs + retained
            val saved = if (all.isEmpty()) emptyList() else {
                meter.phase(Phase.SAVE)
                try {
                    storage.save(all, progress) {
                        commit()
                        meter.phase(Phase.COMMIT)
                    }
                } catch (e: Exception) {
                    // A failed optional local copy must never cause the sender to retry a delivered file.
                    if (request.action != Action.SEND || e is CancellationException) throw e
                    frame.update { it?.copy(note = context.getString(R.string.png_not_saved)) }
                    emptyList()
                }
            }
            val visible = saved.take(outputs.size)
            if (visible.isNotEmpty() && request.action in listOf(Action.RECEIVE, Action.EXTRACT)) {
                frame.update { it?.copy(title = visible.first().name) }
            }
            val current = frame.value!!
            if (options.history) prefs.record(Record(System.currentTimeMillis(), request.action,
                current.title, current.count, current.peer, current.route, visible, originalOnWire))
            meter.phase(Phase.DONE) { it.copy(saved = visible) }
        } finally {
            dir.deleteRecursively()
        }
    }

    private suspend fun outgoing(): List<Output> {
        val parts = storage.stage(request.sources, dir, progress)
        val preview = request.preview ?: previews.part(parts.first())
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
        val size = OpenYjtp.encodedSize(base.size.toLong(), request.preset.id, wrapped)
        val payload = Outgoing(png.file, png.name, encodedSize = size) {
            linkTrace { "approved encoding start" }
            encode(wrapped, preview, png, base)
            linkTrace { "encoding ready" }
            meter.phase(Phase.CONNECT)
        }
        val transport = hub.connection(peer.route)
        val other = request.alternative
        val radio = hub.connection(Route.NEARBY) as? OpenYjtnpTransport
        fun route(value: Route, lan: Long?, quick: Long?) {
            meter.phase(if (value == Route.LAN) Phase.APPROVAL else Phase.CONNECT) {
                it.copy(route = value, lanSampleNanos = lan, quickSampleNanos = quick)
            }
        }
        if (other != null && transport is LanTransport && radio != null) {
            autoSend(peer.canCompare, { transport.sample(peer) },
                { started -> transport.sendGuarded(peer, payload, this, started) },
                { trial -> radio.send(other, payload, this, trial) }, ::route)
        } else {
            val destination = if (transport == null && other != null) other else peer
            route(destination.route, null, null)
            (hub.connection(destination.route) ?: throw TransferStopped()).send(destination, payload, this)
        }
        commit()
        settle(0)
        if (options.retainPng) retained += png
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
            (coverPng?.inputStream() ?: preset.png(context)).use { OpenYjtp.encode(it, preset.id, parts, out, progress) }
        }
        parts.forEach { it.file.delete() }
        showPng(file)
        return output
    }

    private suspend fun showPng(file: File) {
        settle(MORPH_MS)
        val actual = previews.actual(file)
        meter.phase(Phase.READY) { it.copy(cover = actual) }
        if (motion) delay(260)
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
        val pngs = mutableListOf<File>()
        val ordinary = mutableListOf<Part>()
        for (part in files) {
            job.ensureActive()
            if (part.file.inputStream().buffered().use(OpenYjtp::marked)) pngs += part.file
            else ordinary += part
        }
        if (ordinary.isNotEmpty()) {
            originalOnWire = true
            frame.update { it?.copy(title = ordinary.first().entry.name.displayFileName(), count = ordinary.size) }
            // Keep the new PNG paired with the preview that just transformed into it.
            pngs.add(0, encode(ordinary, previews.part(ordinary.first())).file)
        }
        return restore(pngs)
    }

    private suspend fun restore(pngs: List<File>): List<Output> {
        val restored = mutableListOf<Part>()
        var firstCover: Bitmap? = null
        pngs.forEachIndexed { i, file ->
            val actual = try { previews.actual(file) } catch (_: Exception) { throw InvalidContainer() }
            if (i == 0) firstCover = actual
            val entries = file.inputStream().buffered().use(OpenYjtp::peekEntries)
            // A bundle temporarily holds both the STORED archive and its extracted files.
            // Its manifest cannot legitimately describe more content than the PNG contains.
            val content = entries.sumOf { it.size }
            if (content > file.length()) throw InvalidContainer()
            storage.checkSpace(if (entries.size > 1) 2 * content else content)
            if (restored.size + entries.size > MAX_FILES) throw InvalidContainer()
            meter.phase(Phase.VERIFY) {
                it.copy(cover = actual, title = entries.first().name.displayFileName(), count = entries.size)
            }
            val parts = file.inputStream().buffered(BLOCK).use {
                OpenYjtp.decode(it, File(dir, "out-$i"), progress) { bytes, total ->
                    if (frame.value?.phase != Phase.EXPAND) meter.phase(Phase.EXPAND)
                    progress(bytes, total)
                }
            }
            restored.addAll(parts)
            if (options.retainPng && request.action == Action.RECEIVE)
                retained += Output(file, pngName(), "image/png", true)
            else file.delete()
        }
        val preview = previews.part(restored.first())
        meter.phase(Phase.DECODE) {
            it.copy(original = preview, cover = firstCover, title = restored.first().entry.name.displayFileName(),
                count = restored.size)
        }
        // Read the staged files back from disk before publishing; the first pass checked the wire bytes.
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
        val message = restored.singleOrNull()?.takeIf { it.entry.mime == CLIP_MIME &&
            it.entry.size in 1L..CLIP_LIMIT.toLong() && request.action == Action.RECEIVE }
        if (message != null) {
            val text = message.file.readBytes().decodeToString(throwOnInvalidSequence = true)
            frame.update { it?.copy(title = context.getString(R.string.message), messageText = text) }
            return emptyList()
        }
        return restored.map { Output(it.file, it.entry.name,
            if (it.entry.mime == CLIP_MIME) "text/plain" else it.entry.mime, false) }
    }
}
