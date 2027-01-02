package jp.linkserver.yajudrop.transfer.quickshare.independent

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.BluetoothGattCharacteristic.*
import android.bluetooth.le.*
import android.content.Context
import android.os.SystemClock
import jp.linkserver.yajudrop.transfer.TransferStopped
import jp.linkserver.yajudrop.transfer.quickshare.DiscoveryScan
import jp.linkserver.yajudrop.transfer.quickshare.linkTrace
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private val service = DiscoveryScan.quick
private val slots = List(15) { UUID(0x3000L, Long.MIN_VALUE + it) }
private val slotZero = slots.first()
private val upstream = UUID.fromString("00000100-0004-1000-8000-001a11000101")
private val downstream = UUID.fromString("00000100-0004-1000-8000-001a11000102")
private val ccc = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
internal class BleDiscovery(
    private val context: Context,
    private val scope: CoroutineScope,
    id: String,
    local: ByteArray,
    private val accept: (Wire) -> Unit,
) {
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val slot = Advertisement.slot(id, local)
    private var server: BluetoothGattServer? = null
    private val peers = ConcurrentHashMap<BluetoothDevice, BleStream>()
    private val mtu = ConcurrentHashMap<BluetoothDevice, Int>()
    private val notify = BluetoothGattCharacteristic(downstream, PROPERTY_NOTIFY or PROPERTY_INDICATE, 0)
    private var ad: AdvertiseCallback? = null
    private var extended: AdvertisingSetCallback? = null
    private var scan: ScanCallback? = null
    private var probing: Job? = null
    val scanning get() = scan != null
    val listening get() = ad != null || extended != null
    @Volatile private var accepting = true

    private var listener: BluetoothServerSocket? = null
    private lateinit var header: ByteArray
    private var registered = false
    private var retry: Job? = null

    // Other sharing apps can register the same FEF3 slot on this device.
    // Publish the complete record too, so discovery doesn't require a GATT lookup.
    private fun advertiseRecord(sender: BluetoothLeAdvertiser) {
        if (extended != null || manager.adapter?.isLeExtendedAdvertisingSupported != true) return
        val params = AdvertisingSetParameters.Builder().setLegacyMode(false)
            .setConnectable(true).setScannable(false)
            .setInterval(AdvertisingSetParameters.INTERVAL_MEDIUM).build()
        val record = listener?.let { Advertisement.withPsm(slot, it.psm) } ?: slot
        val data = AdvertiseData.Builder().addServiceData(service, record).build()
        val callback = object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
                if (extended !== this) {
                    if (set != null) runCatching { sender.stopAdvertisingSet(this) }
                    return
                }
                if (status != ADVERTISE_SUCCESS) extended = null
                linkTrace { "independent extended advertisement status=$status" }
            }
        }
        extended = callback
        runCatching { sender.startAdvertisingSet(params, data, null, null, null, callback) }
            .onFailure { extended = null }
    }

    // The system and a previous backend can still be releasing advertising
    // slots. Keep the same identity, and never restart a healthy advertiser.
    fun advertise(attempt: Int = 0) {
        if (!accepting || (!registered && listener == null) || ad != null) return
        val sender = manager.adapter?.bluetoothLeAdvertiser ?: return
        val options = AdvertiseSettings.Builder().setConnectable(true)
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED).build()
        val data = AdvertiseData.Builder().addServiceData(service, header).build()
        val callback = object : AdvertiseCallback() {
            override fun onStartFailure(errorCode: Int) {
                if (ad !== this) return
                ad = null
                linkTrace { "independent advertise error=$errorCode" }
                if (attempt < 4 && (errorCode == ADVERTISE_FAILED_TOO_MANY_ADVERTISERS ||
                        errorCode == ADVERTISE_FAILED_INTERNAL_ERROR)) {
                    retry?.cancel()
                    retry = scope.launch {
                        delay(1000L shl attempt)
                        advertise(attempt + 1)
                    }
                }
            }
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                linkTrace { "independent BLE visible" }
                if (ad !== this) runCatching { sender.stopAdvertising(this) }
            }
        }
        ad = callback
        runCatching { sender.startAdvertising(options, data, callback) }.onFailure { ad = null }
        runCatching { advertiseRecord(sender) }.onFailure { linkTrace { "independent extended advertisement unavailable" } }
    }

    private val callbacks = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, value: BluetoothGattService) {
            scope.launch {
                if (status != BluetoothGatt.GATT_SUCCESS || !accepting) return@launch
                registered = true
                advertise()
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, state: Int) {
            if (state == BluetoothProfile.STATE_DISCONNECTED) {
                mtu.remove(device)
                peers.remove(device)?.close()
            }
        }
        override fun onMtuChanged(device: BluetoothDevice, value: Int) {
            mtu[device] = value
            peers[device]?.mtu = value
        }
        override fun onCharacteristicReadRequest(device: BluetoothDevice, request: Int, offset: Int,
            characteristic: BluetoothGattCharacteristic) {
            val valid = accepting && characteristic.uuid == slotZero && offset in 0..slot.size
            server?.sendResponse(device, request, if (valid) 0 else BluetoothGatt.GATT_FAILURE, offset,
                if (valid) slot.copyOfRange(offset, slot.size) else null)
        }
        override fun onDescriptorWriteRequest(device: BluetoothDevice, request: Int, descriptor: BluetoothGattDescriptor,
            prepared: Boolean, respond: Boolean, offset: Int, value: ByteArray) {
            val indicate = value.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE)
            val enabled = indicate || value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            val host = server ?: return
            val valid = accepting && descriptor.uuid == ccc && !prepared && offset == 0 && peers.size < 4
            if (valid && enabled) {
                val stream = BleStream(false, { bytes ->
                    synchronized(notify) {
                        notify.value = bytes
                        host.notifyCharacteristicChanged(device, notify, indicate)
                    }
                }, { wire ->
                    scope.launch { if (accepting) accept(wire) else wire.close() }
                }, {
                    peers.remove(device)
                    host.cancelConnection(device)
                })
                stream.mtu = mtu[device] ?: 23
                peers.putIfAbsent(device, stream)
            } else if (valid) peers.remove(device)?.close()
            if (respond) host.sendResponse(device, request, if (valid) 0 else BluetoothGatt.GATT_FAILURE, offset, null)
        }
        override fun onCharacteristicWriteRequest(device: BluetoothDevice, request: Int,
            characteristic: BluetoothGattCharacteristic, prepared: Boolean, respond: Boolean, offset: Int, value: ByteArray) {
            val stream = peers[device]
            val valid = stream != null && characteristic.uuid == upstream && !prepared && offset == 0
            if (respond) server?.sendResponse(device, request, if (valid) 0 else BluetoothGatt.GATT_FAILURE, offset, null)
            if (valid) stream?.receive(value)
        }
        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            peers[device]?.sent(status == 0)
        }
    }

    // The PSM belongs to this app even when several apps offer identical GATT services.
    private val opening = ConcurrentHashMap.newKeySet<BluetoothSocket>()

    private fun listen(channel: BluetoothServerSocket) = scope.launch(Dispatchers.IO) {
        try {
            while (isActive) {
                val socket = channel.accept()
                if (opening.size >= 4) {
                    socket.close()
                    continue
                }
                opening.add(socket)
                if (!accepting || !isActive) {
                    opening.remove(socket)
                    socket.close()
                    break
                }
                launch { serve(socket) }
            }
        } catch (_: java.io.IOException) {
            if (accepting) linkTrace { "independent L2CAP listener stopped" }
        }
    }

    private suspend fun serve(socket: BluetoothSocket) = coroutineScope<Unit> {
        // Reading from a BluetoothSocket is blocking. Close incomplete handshakes
        // on timeout or when leaving the foreground, without closing an active transfer.
        val timeout = launch {
            delay(10_000)
            if (opening.remove(socket)) runCatching { socket.close() }
        }
        try {
            val packets = Wire(socket.inputStream, socket.outputStream, Wire.BLE, release = socket::close)
            if (!Advertisement.negotiate(packets, slot)) return@coroutineScope
            BleStream(packets) { wire ->
                timeout.cancel()
                scope.launch {
                    if (opening.remove(socket) && accepting) accept(wire) else wire.close()
                }
            }.use { stream ->
                while (isActive) stream.unpack(packets.read())
            }
        } catch (_: Exception) {
            // A disconnect or a switch to Wi-Fi Direct ends this socket only.
            ensureActive()
        } finally {
            timeout.cancel()
            opening.remove(socket)
            runCatching { socket.close() }
        }
    }

    fun start() {
        val channel = runCatching { manager.adapter?.listenUsingInsecureL2capChannel() }.getOrNull()
        listener = channel
        header = Advertisement.header(slot, channel?.psm ?: 0)
        if (channel != null) listen(channel)
        runCatching {
            val host = checkNotNull(manager.openGattServer(context, callbacks))
            server = host
            check(host.addService(BluetoothGattService(service.uuid, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
                addCharacteristic(BluetoothGattCharacteristic(slotZero, PROPERTY_READ, PERMISSION_READ))
                addCharacteristic(BluetoothGattCharacteristic(upstream, PROPERTY_WRITE or PROPERTY_WRITE_NO_RESPONSE, PERMISSION_WRITE))
                notify.addDescriptor(BluetoothGattDescriptor(ccc, BluetoothGattDescriptor.PERMISSION_WRITE or BluetoothGattDescriptor.PERMISSION_READ))
                addCharacteristic(notify)
            }))
        }.onFailure { linkTrace { "independent GATT unavailable" } }
        if (channel != null) advertise()
    }

    fun scan(onPeer: (BluetoothDevice, Advertisement.Identity) -> Unit) {
        if (scanning) return
        val adapter = manager.adapter ?: return
        // The same address can carry a legacy hint and the complete extended
        // advertisement. Suppress repeats of a packet, not the other format.
        val recent = mutableMapOf<Pair<BluetoothDevice, Int>, Long>()
        val pending = mutableSetOf<BluetoothDevice>()
        val gate = Semaphore(1)
        val job = SupervisorJob(scope.coroutineContext.job)
        probing = job
        fun receive(result: ScanResult) {
            val bytes = result.scanRecord?.getServiceData(service) ?: return
            if (bytes.isEmpty()) return
            val device = result.device
            val now = SystemClock.elapsedRealtime()
            val key = device to bytes.contentHashCode()
            if (now - (recent[key] ?: -30000L) < 10000) return
            if (recent.size >= 64) recent.remove(recent.keys.first())
            recent[key] = now
            val identity = if (bytes.size > 24) runCatching { Advertisement.parse(bytes) }.getOrNull() else null
            if (identity != null) {
                linkTrace { "independent BLE direct public=${identity.publicPeer()} classic=${identity.mac != null}" }
                return onPeer(device, identity)
            }
            val count = Advertisement.slots(bytes)
            if (!result.isConnectable || count == 0 || !pending.add(device)) return
            scope.launch(job) {
                try {
                    gate.withPermit {
                        val client = Client(device, null, count)
                        try {
                            client.open()
                            withTimeout(7500) {
                                for (record in client.records) if (probing === job) onPeer(device, record)
                            }
                        } catch (_: Exception) { ensureActive() } finally { client.close() }
                    }
                } finally {
                    pending.remove(device)
                }
            }
        }
        val callback = object : ScanCallback() {
            override fun onScanFailed(errorCode: Int) {
                if (scan === this) scan = null
                linkTrace { "independent scan error=$errorCode" }
            }
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (scan === this) receive(result)
            }
        }
        runCatching { DiscoveryScan.subscribe(adapter, callback) }.onSuccess { scan = callback }
    }

    fun stopScan() {
        probing?.cancel()
        probing = null
        val old = scan ?: return
        scan = null
        DiscoveryScan.unsubscribe(old)
    }

    fun stop() {
        accepting = false
        runCatching { listener?.close() }
        listener = null
        opening.forEach { if (opening.remove(it)) runCatching { it.close() } }
        retry?.cancel()
        stopScan()
        ad?.let { runCatching { manager.adapter?.bluetoothLeAdvertiser?.stopAdvertising(it) } }
        ad = null
        extended?.let { runCatching { manager.adapter?.bluetoothLeAdvertiser?.stopAdvertisingSet(it) } }
        extended = null
        // A background transfer can still be using the GATT socket.
        if (!scope.isActive || peers.isEmpty()) release()
        else scope.coroutineContext.job.invokeOnCompletion { release() }
    }

    private fun release() {
        peers.values.toList().forEach { it.close() }
        runCatching { server?.close() }
        server = null
    }

    suspend fun connect(device: BluetoothDevice, remoteId: String, info: ByteArray): Wire {
        val client = Client(device, info, expectedId = remoteId)
        try {
            client.open()
            return withTimeout(16000) { client.connection.await() }
        } catch (e: Exception) {
            client.close()
            throw e
        }
    }

    private inner class Client(private val device: BluetoothDevice, private val expected: ByteArray?,
        private val count: Int = slots.size, private val expectedId: String? = null) :
        BluetoothGattCallback(), AutoCloseable {
        val records = Channel<Advertisement.Identity>(slots.size)
        val connection = CompletableDeferred<Wire>()
        private lateinit var tx: BluetoothGattCharacteristic
        private lateinit var rx: BluetoothGattCharacteristic
        @Volatile private var gatt: BluetoothGatt? = null
        private val candidates = ArrayDeque<BluetoothGattCharacteristic>()
        private var separateSocket: BluetoothGattService? = null
        private val stream = BleStream(true, { bytes ->
            tx.writeType = WRITE_TYPE_DEFAULT
            tx.value = bytes
            gatt?.writeCharacteristic(tx) == true
        }, { connection.complete(it) }, ::releaseGatt)

        private var released = false

        fun open() {
            val client = device.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE)
                ?: throw TransferStopped()
            // A failure callback can close the stream before connectGatt
            // returns. Never hold our lock across a Bluetooth service call.
            synchronized(this) {
                if (!released) {
                    gatt = client
                    return
                }
            }
            dispose(client)
        }
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (status != 0 || newState == BluetoothProfile.STATE_DISCONNECTED) close()
            else if (newState == BluetoothProfile.STATE_CONNECTED && !gatt.requestMtu(512)) gatt.discoverServices()
        }
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (status == 0) stream.mtu = mtu
            gatt.discoverServices()
        }
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return close()
            // Prefer the service that owns the selected slot. Some phones publish
            // a separate FEF3 for the socket. Never mix its two characteristics
            // across services, or choose arbitrarily among multiple sockets.
            val services = gatt.services.filter { it.uuid == service.uuid }
            separateSocket = services.singleOrNull { it.getCharacteristic(slotZero) == null &&
                it.getCharacteristic(upstream) != null && it.getCharacteristic(downstream) != null }
            for (candidate in services) {
                for (index in 0 until count) candidate.getCharacteristic(slots[index])?.let(candidates::addLast)
            }
            linkTrace { "independent GATT candidates=${candidates.size}" }
            readNext(gatt)
        }
        private fun readNext(gatt: BluetoothGatt) {
            while (candidates.isNotEmpty()) {
                val candidate = candidates.removeFirst()
                if (expected != null) {
                    val owner = candidate.service
                    val socket = if (owner.getCharacteristic(upstream) != null) owner else separateSocket ?: continue
                    tx = socket.getCharacteristic(upstream) ?: continue
                    rx = socket.getCharacteristic(downstream) ?: continue
                }
                if (gatt.readCharacteristic(candidate)) return
            }
            close()
        }
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            val value = if (status == BluetoothGatt.GATT_SUCCESS)
                runCatching { Advertisement.parse(characteristic.value) }.getOrNull() else null
            linkTrace { "independent slot status=$status parsed=${value != null} public=${value?.publicPeer()}" }
            if (value == null || !value.publicPeer()) return readNext(gatt)
            // Stock and an independent receiver can publish different slots
            // under the same Bluetooth address. Enumerate both, then bind to
            // the exact endpoint selected by the user, including its ID.
            if (expected == null) {
                records.trySend(value)
                return readNext(gatt)
            }
            if (value.id != expectedId || !value.info.contentEquals(expected)) return readNext(gatt)
            if (!gatt.setCharacteristicNotification(rx, true)) return close()
            val descriptor = rx.getDescriptor(ccc) ?: return close()
            descriptor.value = if (rx.properties and PROPERTY_NOTIFY != 0) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            if (!gatt.writeDescriptor(descriptor)) close()
        }
        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (status == 0) stream.request() else close()
        }
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (characteristic.uuid == downstream) stream.receive(characteristic.value)
        }
        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            stream.sent(status == 0)
        }
        private fun releaseGatt() {
            val client = synchronized(this) {
                released = true
                gatt.also { gatt = null }
            }
            records.close()
            connection.completeExceptionally(TransferStopped())
            if (client != null) dispose(client)
        }

        private fun dispose(client: BluetoothGatt) {
            try {
                client.disconnect()
            } finally {
                client.close()
            }
        }
        override fun close() = stream.close()
    }
}
