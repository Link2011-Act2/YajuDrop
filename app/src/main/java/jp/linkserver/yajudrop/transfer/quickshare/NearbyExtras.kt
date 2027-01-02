package jp.linkserver.yajudrop.transfer.quickshare

import android.annotation.SuppressLint
import android.bluetooth.le.*
import android.os.ParcelUuid
import android.os.SystemClock
import jp.linkserver.yajudrop.data.utf8Prefix
import jp.linkserver.yajudrop.session.LogoPhase
import jp.linkserver.yajudrop.transfer.displayName
import java.nio.ByteBuffer
import java.util.Base64

/** Optional, non-connectable companion to the legacy connectable advertisement.
 * The rotating ID associates display hints only. Never take a socket address or PSM here.
 */
internal data class NearbyExtra(
    val id: String, val alias: String, val sequence: Int, val angle: Float?,
    val released: Boolean = false, val tick: Int = 0,
) {
    fun encode(): ByteArray {
        val name = alias.utf8Prefix(96).encodeToByteArray()
        val flags = (sequence and 32767) or if (released) 32768 else 0
        val degrees = angle?.let { (it.mod(360f) * 100).toInt() } ?: -1
        return ByteBuffer.allocate(22 + name.size).put(Base64.getUrlDecoder().decode(id))
            .putShort(flags.toShort()).putShort(degrees.toShort()).putShort(tick.toShort()).put(name).array()
    }

    companion object {
        fun decode(bytes: ByteArray): NearbyExtra? {
            if (bytes.size !in 23..118) return null
            val id = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.copyOf(16))
            val buffer = ByteBuffer.wrap(bytes, 16, 6)
            val seq = buffer.short.toInt() and 65535
            val angle = buffer.short.toInt() and 65535
            if (angle >= 36000 && angle != 65535) return null
            val tick = buffer.short.toInt()
            if (tick !in 0..23999) return null
            val name = bytes.decodeToString(22)
            if (!name.encodeToByteArray().contentEquals(bytes.copyOfRange(22, bytes.size))) return null
            if (name.isBlank() || name.displayName() != name) return null
            return NearbyExtra(id, name, seq and 32767, if (angle == 65535) null else angle / 100f, seq >= 32768, tick)
        }
    }
}

/** Scan timestamps and the animation clock share the receiving device's elapsedRealtime. */
internal data class NearbyHint(val packet: NearbyExtra, val scanned: Long) {
    fun replaces(previous: NearbyHint): Boolean {
        val seq = (packet.sequence - previous.packet.sequence).mod(32768)
        if (seq != 0) return seq <= 16384
        // Each release has one sequence. The sender advances its angle while
        // repeating it. A later scan can only improve our estimate if it is
        // ahead of the previous trajectory (less time spent in transit).
        val angle = packet.angle ?: return false
        val last = previous.packet.angle ?: return false
        val elapsed = scanned - previous.scanned
        if (!packet.released || !previous.packet.released || elapsed !in 1..2200) return false
        val lead = (angle - last - elapsed * LogoPhase.SPEED + 180f).mod(360f) - 180f
        return lead > 0.01f
    }

    fun age(now: Long) = (now - scanned).takeIf { it in 0..2200 }?.toInt()
}

@SuppressLint("MissingPermission")
internal class NearbyExtras(private val id: String, private val alias: String) {
    companion object {
        val service = ParcelUuid.fromString("f422c519-e47a-4ae8-9044-9c67657ba702")
        val playback = ParcelUuid.fromString("f422c519-e47a-4ae8-9044-9c67657ba703")
        // A countdown-only client cannot participate in acknowledged rounds.
        val calibration = ParcelUuid.fromString("f422c519-e47a-4ae8-9044-9c67657ba705")
    }

    @Volatile private var active: AdvertisingSet? = null
    private var pendingSince: Long? = null
    private var sequence = 0
    private var last = 0L
    private fun data(angle: Float?, released: Boolean = false) = AdvertiseData.Builder().addServiceData(service,
        NearbyExtra(id, alias, sequence, angle, released, if (released) System.currentTimeMillis().mod(24000) else 0).encode()).build()

    private val callback = object : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
            active = set
            linkTrace { "BLE display advertising status=$status" }
        }
        override fun onAdvertisingSetStopped(set: AdvertisingSet?) { active = null }
        override fun onAdvertisingDataSet(set: AdvertisingSet?, status: Int) {
            if (set === active) pendingSince = null
        }
    }

    fun start(ble: BluetoothLeAdvertiser) {
        val parameters = AdvertisingSetParameters.Builder().setLegacyMode(false)
            .setConnectable(false).setScannable(false)
            .setInterval(AdvertisingSetParameters.INTERVAL_LOW).build()
        ble.startAdvertisingSet(parameters, data(null), null, null, null, callback)
    }

    fun publish(angle: Float?, released: Boolean, repeatRelease: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!released && now - last < 80) return
        last = now
        if (!repeatRelease) sequence++
        val set = active ?: return
        // Keep the wall-clock tick on the wire for older versions only.
        runCatching { set.setAdvertisingData(data(angle, released)) }
    }

    private var countdown: Countdown? = null

    // Some controllers miss the extended packets even while receiving discovery.
    // Only the initiator uses an extra legacy set, and only until playback starts.
    private inner class Countdown(val ble: BluetoothLeAdvertiser) : AdvertisingSetCallback() {
        private var activeSet: AdvertisingSet? = null
        private var lastMillis = Int.MAX_VALUE

        override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
            activeSet = set
            linkTrace { "BLE countdown advertising status=$status" }
        }

        fun update(signal: LogoSignal) {
            if (lastMillis - signal.millis < 32) return
            val first = lastMillis == Int.MAX_VALUE
            lastMillis = signal.millis
            val packet = AdvertiseData.Builder().addServiceData(playback, signal.countdown(id)).build()
            runCatching {
                if (first) {
                    val params = AdvertisingSetParameters.Builder().setLegacyMode(true)
                        .setConnectable(false).setScannable(false)
                        .setInterval(AdvertisingSetParameters.INTERVAL_LOW).build()
                    ble.startAdvertisingSet(params, packet, null, null, null, this)
                } else activeSet?.setAdvertisingData(packet)
            }.onFailure { linkTrace { "BLE countdown unavailable" } }
        }
    }

    fun broadcast(serviceId: ParcelUuid, payload: ByteArray) {
        active?.let { set ->
            // Do not queue stale clock samples behind a slow controller. Retry
            // after one advertising interval if its callback never arrives.
            val now = SystemClock.elapsedRealtime()
            if (pendingSince?.let { now - it < 100 } == true) return@let
            val packet = AdvertiseData.Builder().addServiceData(serviceId, payload).build()
            runCatching {
                set.setAdvertisingData(packet)
                pendingSince = now
            }
        }
    }

    fun show(signal: LogoSignal, ble: BluetoothLeAdvertiser?) {
        broadcast(playback, signal.encode(id))
        if (signal.probe == 0 && ble != null) {
            val backup = countdown ?: Countdown(ble).also { countdown = it }
            backup.update(signal)
        }
    }

    private fun stopCountdown() {
        pendingSince = null
        val old = countdown ?: return
        countdown = null
        runCatching { old.ble.stopAdvertisingSet(old) }
    }

    fun endShow() {
        stopCountdown()
        publish(null, true)
    }

    fun stop(ble: BluetoothLeAdvertiser) {
        stopCountdown()
        active = null
        ble.stopAdvertisingSet(callback)
    }
}
