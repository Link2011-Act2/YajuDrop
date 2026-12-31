package jp.linkserver.yajudrop.transfer.quickshare

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import jp.linkserver.yajudrop.container.Entry
import jp.linkserver.yajudrop.container.Part
import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.*
import java.io.File
import java.util.UUID

internal fun googleAvailable(context: Context): Boolean = try {
    com.google.android.gms.common.GoogleApiAvailabilityLight.getInstance()
        .isGooglePlayServicesAvailable(context) == com.google.android.gms.common.ConnectionResult.SUCCESS
} catch (_: RuntimeException) {
    false
}

/** Main-process adapter. Only descriptors, decisions and counters cross the private binding. */
internal class QuickShareTransport(
    private val context: Context,
    alias: String,
    private val onFound: (Peer) -> Unit,
    private val onLost: (String) -> Unit,
    private val onOffer: (Incoming) -> Boolean,
    private val onWithdraw: (Incoming) -> Unit,
    private val onSearchFailure: () -> Unit,
    private val onStop: () -> Unit,
    private val local: ByteArray = LinkRoles.advertise(Endpoint.encode(alias), android.os.Build.VERSION.SDK_INT <= 30),
) : RadioTransport {
    private val owner = UUID.randomUUID().mostSignificantBits
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ready = CompletableDeferred<Unit>()
    private var radio: IQuickRadio? = null
    private var bound = false
    private var active: Exchange? = null
    override var scanning = false
        private set

    private fun call(operation: IQuickRadio.() -> Unit) {
        val service = radio ?: throw TransferStopped()
        try {
            service.operation()
        } catch (_: RemoteException) {
            disconnected()
            throw TransferStopped()
        }
    }

    private fun disconnected() {
        if (!scope.isActive) return
        val running = ready.isCompleted
        close()
        if (running) onStop()
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!scope.isActive) return
            radio = IQuickRadio.Stub.asInterface(binder)
            try {
                call { open(owner, local, callback) }
            } catch (_: TransferStopped) {
                disconnected()
            }
        }

        override fun onServiceDisconnected(name: ComponentName) = disconnected()
        override fun onBindingDied(name: ComponentName) = disconnected()
        override fun onNullBinding(name: ComponentName) = disconnected()
    }

    override suspend fun start() {
        val intent = Intent(context, QuickShareService::class.java)
        bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        if (!bound) {
            // bindService can register the connection even when the service is unavailable.
            context.unbindService(connection)
            throw TransferStopped()
        }
        withTimeout(20_000) { ready.await() }
    }

    override suspend fun discover() = discover(signal = true)

    suspend fun discover(signal: Boolean) {
        if (scanning) return
        call { discover(owner, true, signal) }
        scanning = true
    }

    override fun stopDiscovery() {
        if (!scanning) return
        scanning = false
        runCatching { call { discover(owner, false, false) } }
    }

    override fun stopAdvertising() {
        stopDiscovery()
        runCatching { call { stopAdvertising(owner) } }
    }

    override fun close() {
        if (!scope.isActive) return
        scope.cancel()
        scanning = false
        active?.finish(TransferStopped())
        ready.completeExceptionally(TransferStopped())
        runCatching { radio?.close(owner) }
        radio = null
        if (bound) {
            bound = false
            context.unbindService(connection)
        }
    }

    override suspend fun send(peer: Peer, payload: Outgoing, events: TransferEvents) =
        send(peer, payload, events, null)

    suspend fun send(peer: Peer, payload: Outgoing, events: TransferEvents, trial: QuickTrial?) =
        withContext(Dispatchers.Main.immediate) {
            if (active != null) throw Busy()
            val exchange = Exchange(UUID.randomUUID().leastSignificantBits, peer, trial = trial)
            active = exchange
            val preparation = launch {
                exchange.approved.await()
                withContext(Dispatchers.IO) { payload.afterApproval() }
                if (active === exchange) call { proceed(owner, exchange.id) }
            }
            try {
                exchange.run(events) {
                    val directory = payload.file.parentFile?.name ?: throw TransferStopped()
                    val names = payload.originals.map { it.entry.name }.toTypedArray()
                    val types = payload.originals.map { it.entry.mime }.toTypedArray()
                    if (payload.originals.sumOf { it.entry.name.length + it.entry.mime.length } > 32768)
                        throw UnsupportedShare()
                    call { send(owner, exchange.id, peer.address, peer.alias, peer.quickTarget,
                        directory, payload.name, payload.encodedSize, trial != null, names, types, payload.message) }
                }
            } finally {
                preparation.cancel()
            }
        }

    private inner class Exchange(
        val id: Long,
        override val peer: Peer,
        override val digits: String? = null,
        override val names: List<String> = emptyList(),
        val types: List<String> = emptyList(),
        override val size: Long? = null,
        val trial: QuickTrial? = null,
    ) : Incoming {
        override val clipboard = types.singleOrNull() == CLIP_MIME
        val approved = CompletableDeferred<Unit>()
        private val done = CompletableDeferred<Unit>()
        private val entries = arrayOfNulls<Entry>(names.size)
        var events: TransferEvents? = null
        var confirmation: Job? = null
        var declined = false

        fun finish(error: Exception?) {
            if (active !== this) return
            active = null
            confirmation?.cancel()
            if (events == null) onWithdraw(this)
            when {
                declined -> done.cancel()
                error != null -> done.completeExceptionally(error)
                else -> done.complete(Unit)
            }
        }

        suspend fun run(listener: TransferEvents, begin: () -> Unit) {
            if (active !== this) throw TransferStopped()
            events = listener
            try {
                begin()
                done.await()
            } finally {
                if (active === this) {
                    // Do not unbind while the radio is still cancelling the FILE and sending
                    // the terminal frame. A dead service must not block UI cancellation.
                    withContext(NonCancellable) {
                        if (runCatching { call { cancel(owner, id) } }.isSuccess) {
                            withTimeoutOrNull(2_500) { done.join() }
                        }
                    }
                    finish(TransferStopped())
                }
            }
        }

        override fun reject() {
            scope.launch {
                if (active !== this@Exchange) return@launch
                runCatching { call { answer(owner, id, false, "") } }
                finish(Rejected())
            }
        }

        fun staged(index: Int, length: Long, sha256: ByteArray, crc: Long) {
            if (index !in entries.indices || entries[index] != null) return finish(TransferStopped())
            try {
                entries[index] = Entry(names[index], types[index], length, sha256, crc)
            } catch (e: Exception) {
                finish(e)
            }
        }

        override suspend fun receive(dir: File, events: TransferEvents) = withContext(Dispatchers.Main.immediate) {
            run(events) { call { answer(owner, id, true, dir.name) } }
            val staged = entries.map { it ?: throw TransferStopped() }
            if (staged.sumOf { it.size } != size) throw TransferStopped()
            staged.mapIndexed { i, entry -> Part(dir.quickFile(i), entry) }
        }
    }

    private fun dispatch(block: () -> Unit) { scope.launch { block() } }

    private val callback = object : IQuickEvents.Stub() {
        override fun started() = dispatch { ready.complete(Unit) }
        override fun unavailable() = dispatch { disconnected() }
        override fun found(endpoint: String, alias: String, target: String) = dispatch {
            if (scanning) onFound(Peer(Route.QUICK_SHARE, alias, endpoint, quickTarget = target,
                discoveryId = LinkRoles.discoveryId(target)))
        }
        override fun lost(endpoint: String) = dispatch { if (scanning) onLost(endpoint) }
        override fun discoveryFailed() = dispatch {
            if (scanning) {
                scanning = false
                onSearchFailure()
            }
        }

        override fun offer(session: Long, endpoint: String, alias: String, digits: String,
            names: Array<String>, types: Array<String>, size: Long) = dispatch {
            if (active != null) {
                runCatching { call { answer(owner, session, false, "") } }
                return@dispatch
            }
            val item = Exchange(session, Peer(Route.QUICK_SHARE, alias, endpoint), digits,
                names.toList(), types.toList(), size)
            active = item
            if (!onOffer(item)) item.reject()
        }

        override fun approved(session: Long) = dispatch {
            active?.takeIf { it.id == session }?.approved?.complete(Unit)
        }

        override fun measured(session: Long, nanos: Long) = dispatch {
            val exchange = active?.takeIf { it.id == session } ?: return@dispatch
            val trial = exchange.trial ?: return@dispatch
            if (!trial.elapsed.complete(nanos)) return@dispatch
            exchange.confirmation = scope.launch {
                trial.selected.await()
                if (active === exchange) runCatching { call { proceed(owner, session) } }
            }
        }

        override fun confirm(session: Long, digits: String) = dispatch {
            val exchange = active?.takeIf { it.id == session } ?: return@dispatch
            val events = exchange.events ?: return@dispatch
            exchange.confirmation = scope.launch {
                val allow = events.confirm(exchange.peer.alias, digits)
                if (active !== exchange) return@launch
                exchange.declined = !allow
                runCatching { call { answer(owner, session, allow, "") } }
            }
        }

        override fun cover(session: Long, preset: String?) = dispatch {
            val listener = active?.takeIf { it.id == session }?.events ?: return@dispatch
            if (preset != null) scope.launch(Dispatchers.IO) { listener.preset(preset) }
        }

        override fun progress(session: Long, bytes: Long, total: Long, quality: Int) = dispatch {
            active?.takeIf { it.id == session }?.events?.bytes(bytes, total, highBandwidth(quality))
        }
        override fun verifying(session: Long, bytes: Long, total: Long) = dispatch {
            active?.takeIf { it.id == session }?.events?.verifying(bytes, total)
        }
        override fun staged(session: Long, index: Int, size: Long, sha256: ByteArray, crc: Long) = dispatch {
            active?.takeIf { it.id == session }?.staged(index, size, sha256, crc)
        }
        override fun completed(session: Long) = dispatch { active?.takeIf { it.id == session }?.finish(null) }
        override fun failed(session: Long, reason: Int) = dispatch {
            val cause = QuickFailure.entries.getOrNull(reason) ?: QuickFailure.STOPPED
            active?.takeIf { it.id == session }?.finish(cause.exception())
        }
    }
}
