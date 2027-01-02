package jp.linkserver.yajudrop

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.edit
import androidx.work.Configuration
import jp.linkserver.yajudrop.container.*
import jp.linkserver.yajudrop.data.*
import jp.linkserver.yajudrop.session.*
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.quickshare.OWNED_GROUP
import jp.linkserver.yajudrop.transfer.quickshare.UnsupportedShare
import jp.linkserver.yajudrop.transfer.quickshare.recoverDirectGroup
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.*
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException

data class Selection(val sources: List<Source> = emptyList(), val preview: FilePreview? = null,
    val loading: Boolean = false, val message: String? = null)
data class PinPrompt(val device: String, val incorrect: Boolean, val result: CompletableDeferred<String>)

class YajuDrop : Application(), Configuration.Provider {
    // Only the pre-Android 14 update path needs WorkManager. Initialize it on demand.
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setJobSchedulerJobIdRange(10_000, 19_999).build()

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val prefs by lazy { Preferences(this) }
    private val storage by lazy { Storage(this) }
    internal val logo = MutableStateFlow(LogoPhase(android.os.SystemClock.elapsedRealtime() -
        kotlin.random.Random.nextLong(LogoPhase.PERIOD)))
    val frame = MutableStateFlow<Frame?>(null)
    val pin = MutableStateFlow<PinPrompt?>(null)
    val files = MutableStateFlow(Selection())
    val hub by lazy { NetworkHub(this, scope, prefs, { active }, { visible }) }
    val active get() = frame.value?.phase?.ended == false
    @Volatile var visible = false
    private val journal by lazy { getSharedPreferences("session", MODE_PRIVATE) }
    private var selectionJob: Job? = null
    private lateinit var recovery: Job
    private var pending: Request? = null
    private var cancelBeforeStart = false
    private var running: Job? = null
    private var last: Request? = null
    @Volatile private var committed = false
    val retryable get() = last != null && frame.value?.route?.needsRediscovery != true

    override fun onCreate() {
        super.onCreate()
        // Only the application process owns journal recovery and the transfer workspace.
        if (getProcessName() != packageName) return
        val previous = Action.entries.firstOrNull { it.name == journal.getString("active", null) }
        if (previous != null) {
            frame.value = Frame(previous, Phase.FAILED, "", error = when (previous) {
                Action.RECEIVE -> getString(R.string.receive_interrupted)
                Action.SEND -> getString(R.string.send_interrupted)
                else -> getString(R.string.convert_interrupted)
            })
        }
        scope.launch(Dispatchers.IO) { prefs.loadHistory() }
        recovery = scope.launch(Dispatchers.IO) {
            if (previous == Action.SEND || previous == Action.RECEIVE) {
                journal.getString(OWNED_GROUP, null)?.let { recoverDirectGroup(it) }
            }
            storage.recover()
            journal.edit(commit = true) { clear() }
        }
    }

    fun select(uris: List<Uri>) = loadSelection(uris.size) { storage.source(uris[it]) }

    fun removeSelected(index: Int) {
        val remaining = files.value.sources.filterIndexed { i, _ -> i != index }
        if (remaining.isEmpty()) clearSelection() else loadSelection(remaining.size) { remaining[it] }
    }

    fun paste(clip: android.content.ClipData?, error: String = getString(R.string.paste_invalid)) {
        if (clip == null || clip.itemCount == 0) {
            files.update { it.copy(message = getString(R.string.clipboard_empty)) }
            return
        }
        loadSelection(clip.itemCount, error) { i ->
            val item = clip.getItemAt(i)
            val uri = item.uri
            if (uri?.scheme == "content") storage.source(uri) else {
                val text = (item.text?.toString() ?: uri?.takeIf { it.scheme in listOf("http", "https") }?.toString())
                require(!text.isNullOrEmpty())
                val bytes = text.encodeToByteArray()
                val suffix = if (clip.itemCount == 1) "" else "-${i + 1}"
                Source(Uri.EMPTY, getString(R.string.clipboard_filename, suffix), "text/plain", bytes.size.toLong(), bytes)
            }
        }
    }

    private fun loadSelection(count: Int, error: String = getString(R.string.file_unreadable), read: (Int) -> Source) {
        val previous = files.value.copy(loading = false)
        selectionJob?.cancel()
        if (count !in 1..MAX_FILES) {
            files.value = previous.copy(message = resources.getQuantityString(R.plurals.selection_limit, MAX_FILES, MAX_FILES))
            return
        }
        files.value = Selection(loading = true)
        selectionJob = scope.launch {
            try {
                val sources = withContext(Dispatchers.IO) {
                    List(count) { index ->
                        ensureActive()
                        read(index)
                    }
                }
                files.value = Selection(sources)
                // Keep startup cleanup from deleting a new APK preview mid-copy.
                recovery.join()
                val preview = withContext(Dispatchers.IO) {
                    Previews(this@YajuDrop) { ensureActive() }.sources(sources)
                }
                files.update { it.copy(preview = preview) }
            } catch (e: Exception) {
                if (isActive) files.value = previous.copy(message = error)
            }
        }
    }

    fun clearSelection() {
        selectionJob?.cancel()
        files.value = Selection()
    }

    fun accept(offer: Incoming) {
        if (!visible || active || frame.value?.awaitingCopy == true || running != null || pending != null) return
        if (!hub.claim(offer)) return
        dismiss()
        begin(Request(Action.RECEIVE, prefs.options.value.preset, emptyList(), offer.peer, offer, null))
    }

    fun begin(action: Action, peer: Peer? = null) {
        val items = files.value
        if (action == Action.RECEIVE || items.sources.isEmpty()) return
        begin(Request(action, prefs.options.value.preset, items.sources,
            peer, null, if (action == Action.SEND || action == Action.ENCODE) items.preview else null,
            action == Action.SEND && prefs.options.value.automatic && peer?.canUseNearby() == true))
    }

    private fun begin(req: Request) {
        if (active || running != null || pending != null) return
        if (req.incoming == null && hub.incoming.value != null) return
        if (req.action == Action.SEND && (req.peer == null || hub.connection(req.peer.route) == null)) {
            frame.value = null
            return
        }
        val originals = req.incoming?.originalNames.orEmpty()
        val names = originals.ifEmpty { req.incoming?.names ?: req.sources.map { it.name } }
        val first = when {
            req.action != Action.RECEIVE -> names.firstOrNull().orEmpty()
            req.incoming?.clipboard == true -> getString(R.string.clipboard)
            originals.isNotEmpty() -> originals.first().displayFileName()
            else -> names.firstOrNull { !it.isTransferPngName() }?.displayFileName().orEmpty()
        }
        frame.value = Frame(req.action, Phase.PREPARE, first, req.peer?.alias?.ifEmpty { getString(R.string.device_unnamed) },
            names.size.coerceAtLeast(1), req.preview, route = req.peer?.route,
            comparingRoutes = req.automaticLan,
            outgoingCover = req.preset.takeIf { req.action == Action.ENCODE || req.action == Action.SEND })
        hub.stopSearch(keepNearby = req.automaticLan)
        hub.dismiss()
        // A radio failure restarts discovery. Keep the user's selected files, but
        // never re-encode and reconnect to an expired ID or guess by display name.
        last = req.takeIf { it.incoming == null && it.peer?.route?.needsRediscovery != true }
        if (req.action != Action.RECEIVE) selectionJob?.cancel()
        committed = false
        cancelBeforeStart = false
        pending = req
        try {
            startForegroundService(Intent(this, TransferService::class.java))
        } catch (_: Exception) { serviceFailure() }
    }

    fun serviceFailure() {
        hub.stopSearch()
        pending?.incoming?.reject()
        pending = null
        frame.update { it?.copy(phase = Phase.FAILED, error = getString(R.string.start_failed)) }
    }

    fun runPending(finish: () -> Unit) {
        val request = pending ?: return
        pending = null
        if (cancelBeforeStart) {
            frame.update { it?.copy(phase = Phase.CANCELLED, pairingCode = null) }
            finish()
            return
        }
        hub.protectTransfer(request.peer?.route)
        val task = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            var cleared = false
            fun clearJournal() {
                if (!cleared) {
                    journal.edit(commit = true) { clear() }
                    cleared = true
                }
            }
            try {
                recovery.join()
                journal.edit(commit = true) { putString("active", request.action.name) }
                Pipeline(this@YajuDrop, storage, prefs, frame, request, hub, { alias, incorrect ->
                    val prompt = PinPrompt(alias.ifEmpty { getString(R.string.device_unnamed) }, incorrect, CompletableDeferred())
                    pin.value = prompt
                    try { prompt.result.await() } finally { pin.value = null }
                }, {
                    synchronized(this@YajuDrop) {
                        coroutineContext.ensureActive()
                        committed = true
                    }
                }).execute(::clearJournal)
            } catch (e: Exception) {
                request.incoming?.reject()
                // Closing a blocked Bluetooth read on user cancellation can
                // surface an IOException before the cancellation exception.
                val cancelled = !isActive || (e is CancellationException && e !is TimeoutCancellationException)
                frame.update { it?.copy(phase = if (cancelled) Phase.CANCELLED else Phase.FAILED,
                    pairingCode = null, interruptedTransfer = it.phase == Phase.TRANSFER,
                    error = if (cancelled) null else errorText(e, it.phase)) }
            } finally {
                clearJournal()
            }
        }
        running = task
        task.invokeOnCompletion {
            scope.launch {
                hub.stopSearch()
                running = null
                if (active) frame.update { it?.copy(phase = Phase.CANCELLED, pairingCode = null) }
                if (!visible) hub.stop()
                else hub.refreshIfNeeded()
                finish()
            }
        }
        task.start()
    }

    @Synchronized fun cancel() {
        if (committed) return
        pending?.let {
            // Android still requires startForeground even if a cancellation
            // arrives before onStartCommand. Finish there without starting I/O.
            if (!cancelBeforeStart) {
                cancelBeforeStart = true
                hub.stopSearch()
                it.incoming?.reject()
            }
            return
        }
        running?.cancel()
    }

    fun retry() { if (retryable) last?.let { begin(it) } }
    fun dismiss() {
        if (active) return
        if (frame.value?.let { it.phase == Phase.DONE && it.action != Action.RECEIVE } == true) clearSelection()
        frame.value = null
        last = null
    }

    private fun errorText(e: Exception, phase: Phase): String = when {
        e is NoSpace || e.message?.contains("ENOSPC") == true -> getString(R.string.no_space)
        e is InvalidContainer && phase == Phase.PREPARE -> getString(R.string.invalid_file)
        e is InvalidContainer && (phase == Phase.TRANSFER || phase == Phase.SAVE) -> getString(R.string.corrupt_transfer)
        e is InvalidContainer -> getString(R.string.invalid_png)
        e is Rejected -> getString(R.string.rejected)
        e is UnsupportedShare -> getString(R.string.unsupported_share)
        e is Busy -> getString(R.string.peer_busy)
        e is TransferStopped && phase == Phase.CONNECT -> getString(R.string.connect_failed)
        e is TransferStopped -> getString(R.string.connection_lost)
        e is PinRequired -> getString(R.string.check_lan_pin)
        e is SSLException || e is PeerChanged -> getString(R.string.peer_changed)
        e is TimeoutCancellationException || e is SocketTimeoutException -> getString(R.string.timeout)
        e is SecurityException -> getString(R.string.access_denied)
        e is FileNotFoundException -> getString(R.string.file_not_found)
        phase == Phase.SAVE || phase == Phase.COMMIT -> getString(R.string.save_failed)
        phase.connecting || phase == Phase.TRANSFER -> getString(R.string.transfer_failed)
        phase == Phase.VERIFY || phase == Phase.EXPAND || phase == Phase.DECODE -> getString(R.string.restore_failed)
        else -> getString(R.string.process_failed)
    }
}
