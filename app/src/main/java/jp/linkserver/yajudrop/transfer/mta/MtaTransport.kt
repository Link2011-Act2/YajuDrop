package jp.linkserver.yajudrop.transfer.mta

import android.content.Context
import android.os.SystemClock
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.quickshare.linkTrace
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap

internal class MtaTransport(private val context: Context, private val alias: String,
    found: (Peer) -> Unit, private val lost: (String) -> Unit, pending: (Incoming) -> Boolean,
    clear: (Incoming) -> Unit, failure: () -> Unit) : RadioTransport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val transfer = Mutex()
    private val devices = ConcurrentHashMap<String, Long>()
    private val radio = MtaRadio(context, alias, {
        devices[it.address] = SystemClock.elapsedRealtime()
        found(it)
    }, failure) { config ->
        scope.launch {
            if (!transfer.tryLock()) return@launch
            try {
                linkTrace { "MTA invitation received" }
                context.receiveMta(config, pending, clear)
            } catch (e: Exception) {
                linkTrace { "MTA receive failed ${e.javaClass.simpleName}" }
            } finally { transfer.unlock() }
        }
    }
    private var search: Job? = null
    override val scanning get() = search?.isActive == true
    override suspend fun start() = radio.advertise()
    override suspend fun discover() {
        if (scanning) return
        radio.scan()
        search = scope.launch {
            while (isActive) {
                delay(3000)
                devices.forEach { (id, time) ->
                    if (SystemClock.elapsedRealtime() - time > 15000 && devices.remove(id, time)) lost(id)
                }
            }
        }
    }
    override fun stopDiscovery() {
        val active = search ?: return
        active.cancel()
        search = null
        devices.clear()
        runCatching { radio.stopScan() }
    }
    override fun stopAdvertising() = radio.stop()
    override fun close() {
        scope.cancel()
        runCatching { stopDiscovery() }
        runCatching { stopAdvertising() }
    }
    override suspend fun send(peer: Peer, payload: Outgoing, events: TransferEvents) {
        if (!transfer.tryLock()) throw Busy()
        try { context.sendMta(radio, alias, peer, payload, events) } finally { transfer.unlock() }
    }
}
