package jp.linkserver.yajudrop.session

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import jp.linkserver.yajudrop.container.*
import jp.linkserver.yajudrop.data.*
import jp.linkserver.yajudrop.transfer.*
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
    private val transport: Transport?,
    private val confirmation: suspend (String, String) -> Boolean,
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

    override fun bytes(done: Long, total: Long) {
        if (!job.isActive) return
        if (frame.value?.phase == Phase.CONNECT) meter.phase(Phase.TRANSFER)
        if (frame.value?.phase == Phase.TRANSFER) meter.progress(done, total)
    }

    override fun preset(id: String) {
        val preset = Preset.find(id) ?: return
        val cover = preset.image(context)
        frame.update { if (job.isActive && it?.phase in listOf(Phase.TRANSFER, Phase.CONNECT)) it?.copy(cover = cover) else it }
    }

    override fun useLocalCover() = preset(request.preset.id)

    override suspend fun confirm(alias: String, digits: String) = confirmation(alias, digits)
    override suspend fun pin(alias: String, incorrect: Boolean) = requestPin(alias, incorrect)

    override fun items(first: String, count: Int) {
        if (!job.isActive) return
        frame.update { it?.copy(title = first.displayName(), count = count) }
    }

    private suspend fun settle(minimum: Long) {
        meter.finish()
        if (motion) {
            delay((minimum - (SystemClock.elapsedRealtime() - frame.value!!.started)).coerceAtLeast(0))
            delay(260)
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
                    frame.update { it?.copy(note = "この端末にPNGを保存できませんでした") }
                    emptyList()
                }
            }
            val visible = saved.take(outputs.size)
            if (visible.isNotEmpty() && request.action in listOf(Action.RECEIVE, Action.EXTRACT)) {
                frame.update { it?.copy(title = visible.first().name) }
            }
            val current = frame.value!!
            if (options.history) prefs.record(Record(System.currentTimeMillis(), request.action,
                current.title, current.count, current.peer, request.peer?.route, visible, originalOnWire))
            meter.phase(Phase.DONE) { it.copy(saved = visible) }
        } finally {
            dir.deleteRecursively()
        }
    }

    private suspend fun outgoing(): List<Output> {
        val parts = storage.stage(request.sources, dir, progress)
        val png = encode(parts, request.preview ?: previews.part(parts.first()))
        if (request.action == Action.ENCODE) return listOf(png)
        meter.phase(Phase.CONNECT)
        checkNotNull(transport).send(request.peer!!, Outgoing(png.file, request.preset.id, png.name), this)
        commit()
        settle(0)
        if (options.retainPng) retained += png
        return emptyList()
    }

    private suspend fun encode(parts: List<Part>, preview: FilePreview): Output {
        val preset = request.preset
        val file = File(dir, "encoded.png")
        storage.checkSpace(parts.sumOf { it.entry.size })
        val base = preset.image(context)
        meter.phase(Phase.ENCODE) {
            it.copy(original = preview, cover = base, title = parts.first().entry.name, count = parts.size)
        }
        file.outputStream().buffered(BLOCK).use { out ->
            preset.png(context).use { OpenYjtp.encode(it, preset.id, parts, out, progress) }
        }
        parts.forEach { it.file.delete() }
        settle(MORPH_MS)
        val actual = previews.actual(file)
        meter.phase(Phase.READY) { it.copy(cover = actual) }
        if (motion) delay(260)
        return Output(file, pngName(), "image/png", true)
    }

    private fun pngName() = "YajuDrop-${UUID.randomUUID().toString().take(8)}.png"

    private suspend fun incoming(): List<Output> {
        val offer = request.incoming!!
        offer.size?.let(storage::checkSpace)
        meter.phase(Phase.CONNECT)
        val files = offer.receive(dir, this)
        settle(0)
        meter.phase(Phase.VERIFY)
        val (containers, ordinary) = files.partition { wire ->
            wire.containerOnly || wire.file.inputStream().use { input ->
                val prefix = ByteArray(41)
                wire.file.length() >= prefix.size && run {
                    DataInputStream(input).readFully(prefix)
                    OpenYjtp.marked(prefix)
                }
            }
        }
        val pngs = containers.map { it.file }.toMutableList()
        if (ordinary.isNotEmpty()) {
            originalOnWire = true
            frame.update { it?.copy(title = ordinary.first().name.displayName(), count = ordinary.size) }
            val total = ordinary.sumOf { it.file.length() }
            var done = 0L
            val parts = ordinary.mapIndexed { i, wire ->
                val part = wire.file.inputStream().use { source ->
                    source.stage(File(dir, "raw-$i"), wire.name, wire.mime, wire.file.length()) {
                        progress(done + it, total)
                    }
                }
                wire.file.delete()
                done += part.entry.size
                part
            }
            // Keep the new PNG paired with the preview that just transformed into it.
            pngs.add(0, encode(parts, previews.part(parts.first())).file)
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
                it.copy(cover = actual, title = entries.first().name.displayName(), count = entries.size)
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
            it.copy(original = preview, cover = firstCover, title = restored.first().entry.name, count = restored.size)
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
        return restored.map { Output(it.file, it.entry.name, it.entry.mime, false) }
    }
}
