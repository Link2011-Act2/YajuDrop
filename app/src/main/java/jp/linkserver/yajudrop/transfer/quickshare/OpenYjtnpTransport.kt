package jp.linkserver.yajudrop.transfer.quickshare

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.ParcelUuid
import android.os.SystemClock
import jp.linkserver.yajudrop.data.utf8Prefix
import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.*
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** Legacy-size connectable advertisements. Only an ephemeral routing ID, PSM and short name are public. */
@SuppressLint("MissingPermission")
internal class OpenYjtnpTransport(
    private val context: Context, private val alias: String, private val local: ByteArray,
    private val found: (Peer) -> Unit, private val lost: (String) -> Unit,
    private val offer: (Incoming) -> Boolean, private val withdraw: (Incoming) -> Unit,
    private val failed: () -> Unit,
) : RadioTransport {
    private val service = ParcelUuid.fromString("f422c519-e47a-4ae8-9044-9c67657ba701")
    // Reserve the low 56 bits of the response UUID for the rest of the
    // rotating ID, leaving all 13 bytes of legacy service data for the alias.
    private val prefix = java.util.UUID.fromString("f422c519-e47a-4ae9-9100-000000000000")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = AtomicBoolean()
    private val id = LinkRoles.discoveryId(LinkRoles.target(local))
    private val adapter get() = context.getSystemService(BluetoothManager::class.java).adapter
    private var listener: BluetoothServerSocket? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private val ready = CompletableDeferred<Unit>()
    private val advertising = object : AdvertiseCallback() {
        override fun onStartSuccess(settings: AdvertiseSettings) { ready.complete(Unit) }
        override fun onStartFailure(errorCode: Int) {
            linkTrace { "BLE advertising error=$errorCode" }
            ready.completeExceptionally(TransferStopped())
        }
    }

    override suspend fun start() {
        val server = adapter.listenUsingInsecureL2capChannel()
        listener = server
        val bytes = java.util.Base64.getUrlDecoder().decode(id)
        val data = byteArrayOf(server.psm.toByte()) + bytes.copyOfRange(0, 9)
        val low = java.nio.ByteBuffer.wrap(bytes, 8, 8).long and 0x00ffffffffffffffL
        val nameKey = ParcelUuid(java.util.UUID(prefix.mostSignificantBits, prefix.leastSignificantBits or low))
        val response = alias.displayName().utf8Prefix(13).encodeToByteArray()
        val settings = AdvertiseSettings.Builder().setConnectable(true)
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY).build()
        val ble = adapter.bluetoothLeAdvertiser ?: throw TransferStopped()
        advertiser = ble
        ble.startAdvertising(settings, AdvertiseData.Builder().addServiceData(service, data).build(),
            AdvertiseData.Builder().addServiceData(nameKey, response).build(), advertising)
        withTimeout(3000) { ready.await() }
        linkTrace { "BLE listening" }
        scope.launch {
            try {
                while (isActive) {
                    val socket = server.accept()
                    if (!busy.compareAndSet(false, true)) {
                        socket.close()
                        continue
                    }
                    launch {
                        try {
                            val session = BleSession(context, alias, id)
                            session.run(socket, false) { session.receive(it, offer, withdraw) }
                        } catch (e: Exception) {
                            linkTrace { "BLE incoming ended type=${e.javaClass.simpleName}" }
                        } finally {
                            busy.set(false)
                            runCatching { socket.close() }
                        }
                    }
                }
            } catch (_: IOException) {
                withContext(Dispatchers.Main) { if (listener === server) failed() }
            }
        }
    }

    private data class Target(val device: BluetoothDevice, val psm: Int, val seen: Long)
    private val targets = linkedMapOf<String, Target>()
    private var expiry: Job? = null
    private var scan: ScanCallback? = null
    override val scanning get() = scan != null

    override suspend fun discover() {
        if (scanning) return
        val ble = adapter.bluetoothLeScanner ?: throw TransferStopped()
        scanner = ble
        targets.clear()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (scan !== this) return
                val record = result.scanRecord ?: return
                val first = record.getServiceData(service) ?: return
                val keyData = record.serviceData?.keys?.singleOrNull {
                    it.uuid.mostSignificantBits == prefix.mostSignificantBits &&
                        it.uuid.leastSignificantBits ushr 56 == prefix.leastSignificantBits ushr 56
                } ?: return
                val second = record.getServiceData(keyData) ?: return
                if (first.size != 10 || second.size !in 1..13) return
                val psm = first[0].toInt() and 255
                if (psm !in 128..255) return
                val bytes = ByteArray(16)
                java.nio.ByteBuffer.wrap(bytes, 8, 8).putLong(keyData.uuid.leastSignificantBits)
                first.copyInto(bytes, 0, 1, 10)
                val target = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
                if (target == id) return
                val key = "ble-$target"
                val label = second.decodeToString().displayName()
                if (targets.size >= 64 && key !in targets) return
                val previous = targets.put(key, Target(result.device, psm, SystemClock.elapsedRealtime()))
                if (previous != null && previous.device == result.device && previous.psm == psm) return
                linkTrace { "discovery found private=true ble" }
                found(Peer(Route.NEARBY, label, key, quickTarget = key, direct = true, discoveryId = target))
            }

            override fun onScanFailed(errorCode: Int) {
                if (scan !== this) return
                linkTrace { "BLE scan error=$errorCode" }
                stopDiscovery()
                failed()
            }
        }
        scan = callback
        val filter = ScanFilter.Builder().setServiceData(service, byteArrayOf()).build()
        ble.startScan(listOf(filter), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        linkTrace { "discovery started private=true ble" }
        expiry = scope.launch(Dispatchers.Main) {
            while (isActive) {
                delay(2000)
                val now = SystemClock.elapsedRealtime()
                targets.filterValues { now - it.seen > 12000 }.keys.forEach { targets.remove(it); lost(it) }
            }
        }
    }

    override fun stopDiscovery() {
        expiry?.cancel()
        val old = scan ?: return
        scan = null
        runCatching { scanner?.stopScan(old) }
    }

    override fun stopAdvertising() {
        stopDiscovery()
        val server = listener
        listener = null
        runCatching { advertiser?.stopAdvertising(advertising) }
        runCatching { server?.close() }
    }

    override fun close() {
        stopAdvertising()
        scope.cancel()
        targets.clear()
    }

    override suspend fun send(peer: Peer, payload: Outgoing, events: TransferEvents) =
        send(peer, payload, events, null)

    suspend fun send(peer: Peer, payload: Outgoing, events: TransferEvents, trial: QuickTrial?) {
        val dest = withContext(Dispatchers.Main.immediate) { targets[peer.address] } ?: throw LinkUnavailable()
        if (!busy.compareAndSet(false, true)) throw Busy()
        try {
            withContext(Dispatchers.IO) {
                linkTrace { "request start private=true ble" }
                val start = SystemClock.elapsedRealtime()
                for (attempt in 0..1) {
                    try {
                        dest.device.createInsecureL2capChannel(dest.psm).use { socket ->
                            val session = BleSession(context, alias, id)
                            session.run(socket, true) { session.send(peer, payload, events, trial, it) }
                        }
                        break
                    } catch (e: LinkUnavailable) {
                        // Only connect() failed. No TLS or offer bytes have been sent.
                        if (attempt != 0 || SystemClock.elapsedRealtime() - start > 1500) throw e
                        linkTrace { "BLE socket retry before handshake" }
                        delay(180)
                    }
                }
            }
        } finally {
            busy.set(false)
        }
    }
}
