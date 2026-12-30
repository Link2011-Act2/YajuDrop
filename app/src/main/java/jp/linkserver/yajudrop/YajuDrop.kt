package jp.linkserver.yajudrop

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.edit
import jp.linkserver.yajudrop.container.*
import jp.linkserver.yajudrop.data.*
import jp.linkserver.yajudrop.session.*
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.quickshare.UnsupportedShare
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.*
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException

data class Selection(val sources: List<Source> = emptyList(), val preview: FilePreview? = null,
    val loading: Boolean = false, val message: String? = null)
data class Confirmation(val device: String, val digits: String, val result: CompletableDeferred<Boolean>)
data class PinPrompt(val device: String, val incorrect: Boolean, val result: CompletableDeferred<String>)

class YajuDrop : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val prefs by lazy { Preferences(this) }
    private val storage by lazy { Storage(this) }
    internal val logo = MutableStateFlow(LogoPhase(android.os.SystemClock.elapsedRealtime() -
        kotlin.random.Random.nextLong(LogoPhase.PERIOD)))
    val frame = MutableStateFlow<Frame?>(null)
    val confirm = MutableStateFlow<Confirmation?>(null)
    val pin = MutableStateFlow<PinPrompt?>(null)
    val files = MutableStateFlow(Selection())
    val hub by lazy { NetworkHub(this, scope, prefs, { active }, { visible }) }
    val active get() = frame.value?.phase?.ended == false
    @Volatile var visible = false
    private val journal by lazy { getSharedPreferences("session", MODE_PRIVATE) }
    private var selectionJob: Job? = null
    private lateinit var recovery: Job
    private var pending: Request? = null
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
                Action.RECEIVE -> "受信が中断されました。相手にもう一度送ってもらってください"
                Action.SEND -> "送信が中断されました。相手に届いているか確認してください"
                else -> "変換が中断されました。もう一度ファイルを選んでください"
            })
        }
        recovery = scope.launch(Dispatchers.IO) {
            storage.recover()
            journal.edit(commit = true) { clear() }
        }
    }

    fun select(uris: List<Uri>) = loadSelection(uris.size) { storage.source(uris[it]) }

    fun removeSelected(index: Int) {
        val remaining = files.value.sources.filterIndexed { i, _ -> i != index }
        if (remaining.isEmpty()) clearSelection() else loadSelection(remaining.size) { remaining[it] }
    }

    fun paste(clip: android.content.ClipData?, error: String = "貼り付けられない内容です") {
        if (clip == null || clip.itemCount == 0) {
            files.update { it.copy(message = "クリップボードは空です") }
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
                Source(Uri.EMPTY, "クリップボード$suffix.txt", "text/plain", bytes.size.toLong(), bytes)
            }
        }
    }

    private fun loadSelection(count: Int, error: String = "ファイルを読み込めません", read: (Int) -> Source) {
        val previous = files.value.copy(loading = false)
        selectionJob?.cancel()
        if (count !in 1..MAX_FILES) {
            files.value = previous.copy(message = "選べるファイルは最大${MAX_FILES}個です")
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
                    Previews(this@YajuDrop) { ensureActive() }.source(sources.first())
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
        if (!visible || active || running != null || pending != null) return
        if (!hub.claim(offer)) return
        dismiss()
        begin(Request(Action.RECEIVE, prefs.options.value.preset, emptyList(), offer.peer, offer, null))
    }

    fun begin(action: Action, peer: Peer? = null) {
        val items = files.value
        if (action == Action.RECEIVE || items.sources.isEmpty()) return
        begin(Request(action, prefs.options.value.preset, items.sources,
            peer, null, if (action == Action.SEND || action == Action.ENCODE) items.preview else null,
            if (action == Action.SEND) hub.alternative(peer) else null))
    }

    private fun begin(req: Request) {
        if (active || running != null || pending != null) return
        if (req.incoming == null && hub.incoming.value != null) return
        if (req.action == Action.SEND && (req.peer == null || hub.connection(req.peer.route) == null)) {
            frame.value = null
            return
        }
        val names = req.incoming?.names ?: req.sources.map { it.name }
        val first = if (req.action == Action.RECEIVE) {
            if (req.incoming?.clipboard == true) "クリップボード"
            else names.firstOrNull { !it.isTransferPngName() }?.displayFileName().orEmpty()
        } else names.firstOrNull().orEmpty()
        frame.value = Frame(req.action, Phase.PREPARE, first, req.peer?.alias,
            names.size.coerceAtLeast(1), req.preview, route = req.peer?.route,
            outgoingCover = req.preset.takeIf { req.action == Action.ENCODE || req.action == Action.SEND })
        hub.stopSearch()
        hub.dismiss()
        // A radio failure restarts discovery. Keep the user's selected files, but
        // never re-encode and reconnect to an expired ID or guess by display name.
        last = req.copy(alternative = null).takeIf { it.incoming == null && it.peer?.route?.needsRediscovery != true }
        if (req.action != Action.RECEIVE) selectionJob?.cancel()
        committed = false
        pending = req
        try {
            startForegroundService(Intent(this, TransferService::class.java))
        } catch (_: Exception) { serviceFailure() }
    }

    fun serviceFailure() {
        pending?.incoming?.reject()
        pending = null
        frame.update { it?.copy(phase = Phase.FAILED, error = "処理を開始できません。アプリを開いてもう一度お試しください") }
    }

    fun runPending(finish: () -> Unit) {
        val request = pending ?: return
        pending = null
        if (request.alternative == null) hub.protectTransfer(request.peer?.route)
        val task = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                recovery.join()
                journal.edit(commit = true) { putString("active", request.action.name) }
                Pipeline(this@YajuDrop, storage, prefs, frame, request, hub, { alias, digits ->
                    val prompt = Confirmation(alias, digits, CompletableDeferred())
                    confirm.value = prompt
                    try { prompt.result.await() } finally { confirm.value = null }
                }, { alias, incorrect ->
                    val prompt = PinPrompt(alias, incorrect, CompletableDeferred())
                    pin.value = prompt
                    try { prompt.result.await() } finally { pin.value = null }
                }, {
                    synchronized(this@YajuDrop) {
                        coroutineContext.ensureActive()
                        committed = true
                    }
                }).execute()
            } catch (e: Exception) {
                request.incoming?.reject()
                val cancelled = e is CancellationException && e !is TimeoutCancellationException
                frame.update { it?.copy(phase = if (cancelled) Phase.CANCELLED else Phase.FAILED,
                    interruptedTransfer = it.phase == Phase.TRANSFER,
                    error = if (cancelled) null else errorText(e, it.phase)) }
            } finally {
                journal.edit(commit = true) { clear() }
            }
        }
        running = task
        task.invokeOnCompletion {
            scope.launch {
                running = null
                if (active) frame.update { it?.copy(phase = Phase.CANCELLED) }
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
            it.incoming?.reject()
            pending = null
            frame.update { f -> f?.copy(phase = Phase.CANCELLED) }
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
        e is NoSpace || e.message?.contains("ENOSPC") == true -> "空き容量が足りません"
        e is InvalidContainer && phase == Phase.PREPARE -> "ファイルの名前とサイズを確認してください"
        e is InvalidContainer && phase == Phase.TRANSFER -> "受信したデータが壊れています"
        e is InvalidContainer -> "このPNGからファイルを復元できません"
        e is Rejected -> "相手が受信を拒否しました"
        e is UnsupportedShare -> "この種類の共有には対応していません"
        e is Busy -> "相手がほかのファイルを転送中です"
        e is TransferStopped && phase == Phase.CONNECT -> "接続できませんでした"
        e is TransferStopped -> "接続が切れました"
        e is PinRequired -> "相手のLocalSendでPINの設定を確認してください"
        e is SSLException || e is PeerChanged -> "相手を確認できません。端末を選び直してください"
        e is TimeoutCancellationException || e is SocketTimeoutException -> "接続がタイムアウトしました"
        e is SecurityException -> "アクセスが許可されていません"
        e is FileNotFoundException -> "ファイルが見つかりません"
        phase == Phase.SAVE || phase == Phase.COMMIT -> "保存できません。空き容量を確認してください"
        phase.connecting || phase == Phase.TRANSFER -> "転送できません。接続を確認してください"
        phase == Phase.VERIFY || phase == Phase.EXPAND || phase == Phase.DECODE -> "復元できません。ファイルを確認してください"
        else -> "ファイルを処理できません"
    }
}
