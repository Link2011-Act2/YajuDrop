package jp.linkserver.yajudrop.transfer.quickshare

import android.annotation.SuppressLint
import android.bluetooth.*
import android.os.SystemClock.elapsedRealtime
import kotlinx.coroutines.*
import java.io.DataInputStream
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger

/**
 * Optional second path for the same public control packets as the BLE advertisements.
 * This socket never carries files, audio or credentials. Polling the
 * latest state avoids a backlog on reconnect. BLE continues even if L2CAP is unavailable.
 */
@SuppressLint("MissingPermission")
internal class CalibrationChannel(
    private val adapter: BluetoothAdapter,
    private val discoveryId: String,
    private val device: (String) -> BluetoothDevice?,
) {
    private var seen = 0L
    var remote: CalibrationEndpoint? = null
        set(value) {
            field = value
            seen = elapsedRealtime()
        }
    @Volatile var endpoint: CalibrationEndpoint? = null
        private set
    private class Sample(val packet: CalibrationSignal, val at: Long)
    @Volatile private var latest: Sample? = null

    fun publish(packet: CalibrationSignal?, at: Long = elapsedRealtime()) {
        latest = packet?.let { Sample(it, at) }
    }

    suspend fun run(host: Int, self: Int, members: List<Int>, receive: (CalibrationSignal, Long) -> Unit) {
        if (host == self) withContext(Dispatchers.IO) {
            val server = try { adapter.listenUsingInsecureL2capChannel() } catch (_: Exception) { return@withContext }
            val jobs = AtomicInteger()
            val guard = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { runCatching { server.close() } }
            }
            try {
                endpoint = CalibrationEndpoint(discoveryId, server.psm)
                while (isActive) {
                    val socket = server.accept()
                    if (jobs.get() >= members.size + 2) {
                        socket.close()
                        continue
                    }
                    jobs.incrementAndGet()
                    launch {
                        try { exchange(socket, host, members, true, receive) }
                        finally { jobs.decrementAndGet() }
                    }
                }
            } catch (_: Exception) {
                ensureActive()
            } finally {
                endpoint = null
                guard.cancel()
            }
        } else {
            while (currentCoroutineContext().isActive) {
                // A restarted host gets a new PSM. Do not keep connecting to an
                // old channel while waiting for fresh discovery data.
                val target = remote?.takeIf { elapsedRealtime() - seen < 5000 }
                val peer = target?.let { device(it.discoveryId) }
                if (target != null && peer != null) {
                    withContext(Dispatchers.IO) {
                        try {
                            exchange(peer.createInsecureL2capChannel(target.psm), host, members, false, receive)
                        } catch (_: Exception) { ensureActive() }
                    }
                }
                delay(1200)
            }
        }
    }

    private suspend fun exchange(socket: BluetoothSocket, host: Int, members: List<Int>, server: Boolean,
        receive: (CalibrationSignal, Long) -> Unit) = coroutineScope {
        val last = AtomicLong(elapsedRealtime())
        // BluetoothSocket reads/connect are blocking. Closing the socket releases them on cancellation.
        val guard = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                while (elapsedRealtime() - last.get() < 6000) delay(500)
            } finally { runCatching { socket.close() } }
        }
        try {
            if (!server) socket.connect()
            val input = DataInputStream(socket.inputStream)
            val output = socket.outputStream
            var peer = if (server) 0 else host
            var connected = false
            fun send() {
                val sample = latest
                val bytes = sample?.packet?.atSendTime(elapsedRealtime() - sample.at)?.encode() ?: byteArrayOf()
                output.write(byteArrayOf((bytes.size shr 8).toByte(), bytes.size.toByte()) + bytes)
            }
            while (isActive) {
                val requested = elapsedRealtime()
                if (!server) send()
                val size = input.readUnsignedShort()
                if (size > 256) break
                if (size > 0) {
                    val packet = CalibrationSignal.decode(ByteArray(size).also { input.readFully(it) }) ?: break
                    val received = elapsedRealtime()
                    if (packet.host != host || packet.step !in 1..CalibrationSignal.FAILED) break
                    if (peer == 0 && packet.sender in members) peer = packet.sender
                    if (peer != packet.sender) break
                    if (!connected) {
                        connected = true
                        linkTrace { "calibration control connected server=$server" }
                    }
                    // A stalled read cannot supply a reliable countdown. The server
                    // receives probes only; LogoSync bounds those against its clock.
                    if (server || packet.phase != CalibrationPhase.TONE || received - requested <= 300)
                        withContext(Dispatchers.Main.immediate) { receive(packet, received) }
                }
                if (peer == 0) break
                last.set(elapsedRealtime())
                if (server) send()
                delay(if (server) 25 else 80)
            }
        } catch (_: Exception) {
            ensureActive()
        } finally {
            guard.cancel()
        }
    }
}
