package jp.linkserver.yajudrop.transfer.quickshare

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.ParcelUuid
import android.os.SystemClock
import jp.linkserver.yajudrop.data.utf8Prefix
import jp.linkserver.yajudrop.session.LogoPhase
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
    private val playback: (LogoSignal, Long) -> Unit = { _, _ -> },
    private val rotation: (NearbyHint) -> Unit = {},
) : RadioTransport {
    private val service = DiscoveryScan.nearby
    // Reserve the low 56 bits of the response UUID for the rest of the
    // rotating ID, leaving all 13 bytes of legacy service data for the alias.
    private val prefix = java.util.UUID.fromString("f422c519-e47a-4ae9-9100-000000000000")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = AtomicBoolean()
    private val id = LinkRoles.discoveryId(LinkRoles.target(local))
    private val extras = NearbyExtras(id, alias.displayName())
    private val extended get() = adapter.isLeExtendedAdvertisingSupported
    private val adapter get() = context.getSystemService(BluetoothManager::class.java).adapter
    private var listener: BluetoothServerSocket? = null
    private var advertiser: BluetoothLeAdvertiser? = null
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
        if (extended) runCatching { extras.start(ble) }.onFailure { linkTrace { "BLE display unavailable" } }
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
                        }
                    }.invokeOnCompletion {
                        // Also runs when shutdown wins between accept() and
                        // dispatching the child, before its body ever executes.
                        runCatching { socket.close() }
                        busy.set(false)
                    }
                }
            } catch (_: IOException) {
                withContext(Dispatchers.Main) { if (listener === server) failed() }
            }
        }
    }

    private data class Target(val device: BluetoothDevice, val psm: Int, val seen: Long, val short: String, var label: String)
    private var clear: Job? = null
    private var showing = false
    val calibration = kotlinx.coroutines.flow.MutableSharedFlow<Pair<CalibrationSignal, Long>>(extraBufferCapacity = 32)

    fun calibrationChannel() = CalibrationChannel(adapter, id) { key -> targets["ble-$key"]?.device }

    private var lastScanStart = 0L
    fun refreshCalibrationScan() {
        // Keep the listener, advertisements and any healthy L2CAP connections.
        // Some controllers stop delivering extended results without an error.
        if (!scanning || listener == null || SystemClock.elapsedRealtime() - lastScanStart < 12_000) return
        stopScan(refresh = true)
        targets.keys.toList().forEach(lost)
        scope.launch(Dispatchers.Main.immediate) {
            linkTrace { "calibration refreshing scan" }
            try { discover() } catch (_: Exception) { if (isActive) failed() }
        }
    }

    fun calibrate(signal: CalibrationSignal?) {
        clear?.cancel()
        showing = signal != null
        if (signal == null) return extras.endShow()
        // Vary retransmissions for scanners that suppress identical advertisements.
        // Only TONE uses millis as a clock sample.
        val packet = if (signal.phase == CalibrationPhase.TONE) signal else
            signal.copy(millis = SystemClock.elapsedRealtime().mod(LogoSignal.LEAD))
        extras.broadcast(NearbyExtras.calibration, packet.encode())
    }

    // Keep the cancellation on air briefly after the dialog closes. The next
    // calibration or movie cancels this job before publishing its own packets.
    fun abortCalibration(signal: CalibrationSignal) {
        clear?.cancel()
        showing = true
        val data = signal.encode()
        clear = scope.launch(Dispatchers.Main) {
            repeat(10) {
                extras.broadcast(NearbyExtras.calibration, data)
                delay(120)
            }
            showing = false
            extras.endShow()
        }
    }

    fun show(signal: LogoSignal?) {
        clear?.cancel()
        showing = signal != null
        if (signal != null) extras.show(signal, advertiser) else extras.endShow()
    }

    private var rotationSource: String? = null
    private var lastRotation = 0L

    private fun follow(hint: NearbyHint, repeatRelease: Boolean = false) {
        val packet = hint.packet
        if (packet.angle == null || hint.scanned < lastRotation || hint.age(SystemClock.elapsedRealtime()) == null) return
        // An old release must not take control back from the next drag.
        if (repeatRelease && rotationSource != packet.id) return
        lastRotation = hint.scanned
        rotationSource = packet.id
        rotation(hint)
    }

    fun rotate(angle: Float, released: Boolean) {
        if (showing) return
        rotationSource = id
        clear?.cancel()
        val start = SystemClock.elapsedRealtime()
        lastRotation = start
        extras.publish(angle, released)
        clear = scope.launch(Dispatchers.Main) {
            if (released) {
                // Refresh the existing advertising set. A lost last drag update
                // or a slow first scan must not leave everyone at the old angle.
                while (true) {
                    delay(120)
                    val elapsed = SystemClock.elapsedRealtime() - start
                    if (elapsed >= 1800 || rotationSource != id) break
                    extras.publish((angle + elapsed * LogoPhase.SPEED).mod(360f), true, repeatRelease = true)
                }
            } else delay(1500)
            extras.publish(null, true)
        }
    }

    private val targets = linkedMapOf<String, Target>()
    private var expiry: Job? = null
    private var scan: ScanCallback? = null
    override val scanning get() = scan != null

    override suspend fun discover() {
        if (scanning) return
        targets.clear()
        val hints = linkedMapOf<String, NearbyHint>()
        // A controller may suppress duplicate legacy packets for longer than the
        // transfer target timeout. Keep only the IDs seen during this scan for playback.
        val logoPeers = linkedSetOf<String>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (scan !== this) return
                val record = result.scanRecord ?: return
                if (calibration.subscriptionCount.value > 0) {
                    record.getServiceData(NearbyExtras.calibration)?.let { data ->
                        val scanned = result.timestampNanos / 1_000_000
                        val packet = CalibrationSignal.decode(data) ?: return
                        val timed = packet.step == 0 || packet.phase == CalibrationPhase.TONE
                        if (SystemClock.elapsedRealtime() - scanned in 0..(if (timed) 500L else 3000L))
                            calibration.tryEmit(packet to scanned)
                        return
                    }
                }
                record.getServiceData(NearbyExtras.playback)?.let { data ->
                    val signal = LogoSignal.fromPeer(data, logoPeers) ?: return
                    val scanned = result.timestampNanos / 1_000_000
                    if (SystemClock.elapsedRealtime() - scanned in 0..500) playback(signal, scanned)
                    return
                }
                record.getServiceData(NearbyExtras.service)?.let { data ->
                    val extra = NearbyExtra.decode(data) ?: return
                    val key = "ble-${extra.id}"
                    if (extra.id == id) return
                    val prior = hints[key]
                    if (prior == null && hints.size >= 64) hints.remove(hints.keys.first())
                    val hint = NearbyHint(extra, result.timestampNanos / 1_000_000)
                    if (prior != null && !hint.replaces(prior)) return
                    hints[key] = hint
                    val current = targets[key] ?: return
                    if (extra.alias.utf8Prefix(13).trim() != current.short) return
                    follow(hint, repeatRelease = prior?.packet?.sequence == extra.sequence)
                    if (current.label != extra.alias) {
                        current.label = extra.alias
                        found(Peer(Route.NEARBY, extra.alias, key, quickTarget = key, direct = true, discoveryId = extra.id))
                    }
                    return
                }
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
                if (logoPeers.add(target) && logoPeers.size > 64) logoPeers.remove(logoPeers.first())
                val key = "ble-$target"
                val label = second.decodeToString().displayName()
                if (targets.size >= 64 && key !in targets) return
                val previous = targets[key]
                val now = SystemClock.elapsedRealtime()
                if (previous != null && previous.device == result.device && previous.psm == psm && previous.short == label) {
                    targets[key] = previous.copy(seen = now)
                    return
                }
                val hint = hints[key]?.takeIf { it.packet.alias.utf8Prefix(13).trim() == label }
                val display = hint?.packet?.alias ?: label
                targets[key] = Target(result.device, psm, now, label, display)
                if (hint != null && previous == null) follow(hint)
                linkTrace { "discovery found private=true ble" }
                found(Peer(Route.NEARBY, display, key, quickTarget = key, direct = true, discoveryId = target))
            }

            override fun onScanFailed(errorCode: Int) {
                if (scan !== this) return
                linkTrace { "BLE scan error=$errorCode" }
                stopDiscovery()
                failed()
            }
        }
        DiscoveryScan.subscribe(adapter, callback)
        scan = callback
        lastScanStart = SystemClock.elapsedRealtime()
        linkTrace { "discovery started private=true ble" }
        expiry = scope.launch(Dispatchers.Main) {
            while (isActive) {
                delay(2000)
                val now = SystemClock.elapsedRealtime()
                targets.filterValues { now - it.seen > 12000 }.keys.forEach { targets.remove(it); hints.remove(it); lost(it) }
            }
        }
    }

    override fun stopDiscovery() = stopScan(refresh = false)

    private fun stopScan(refresh: Boolean) {
        expiry?.cancel()
        val old = scan ?: return
        scan = null
        DiscoveryScan.unsubscribe(old, refresh)
    }

    override fun stopAdvertising() {
        clear?.cancel()
        stopDiscovery()
        val server = listener
        listener = null
        runCatching { advertiser?.let { extras.stop(it) } }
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
                        val channel = try {
                            dest.device.createInsecureL2capChannel(dest.psm)
                        } catch (e: IOException) {
                            currentCoroutineContext().ensureActive()
                            throw LinkUnavailable().apply { initCause(e) }
                        }
                        channel.use { socket ->
                            val session = BleSession(context, alias, id)
                            session.run(socket, true, trial) { session.send(peer, payload, events, trial, it) }
                        }
                        break
                    } catch (e: LinkUnavailable) {
                        // Only socket creation or connect() failed. No TLS or offer bytes have been sent.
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
