package jp.linkserver.yajudrop.transfer.quickshare

import jp.linkserver.yajudrop.data.utf8Prefix
import jp.linkserver.yajudrop.session.SpeakerTest
import jp.linkserver.yajudrop.transfer.displayName
import java.nio.ByteBuffer

/** A home-screen participant is bound to the invitation they accepted. */
internal class CalibrationLobby(private val self: Int, private val opened: Long, invitedBy: Int? = null) {
    var host = invitedBy ?: self
        private set
    private val joined = linkedMapOf<Int, Long>()
    private var hostSeen = opened
    private var hostCount = 1
    val peers get() = joined.keys.toList()
    val count get() = if (host == self) joined.size + 1 else maxOf(2, hostCount)
    val canStart get() = host == self && joined.isNotEmpty()

    fun announcement(now: Long, name: String) = if (self == host)
        CalibrationSignal(self, age = (now - opened).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            name = name, count = count)
    else CalibrationSignal(self, host)

    fun see(packet: CalibrationSignal, scanned: Long) {
        if (packet.sender == self || packet.step != 0) return
        if (packet.invitation) {
            // Two users may independently open Settings. Compare elapsed durations,
            // never wall clocks. Only use an ID to settle a near-simultaneous open.
            if (host == self) {
                val earlierBy = packet.age - (scanned - opened)
                if (earlierBy < -100 || earlierBy <= 100 && packet.sender > self) return
                host = packet.sender
                joined.clear()
            }
            if (packet.sender == host && scanned >= hostSeen) {
                hostSeen = scanned
                hostCount = packet.count
            }
        } else if (host == self && packet.host == self &&
            (packet.sender in joined || joined.size < LogoSignal.MAX_REPLIES)) {
            joined[packet.sender] = maxOf(scanned, joined[packet.sender] ?: 0L)
        }
    }

    fun active(now: Long): Boolean {
        joined.entries.removeAll { now - it.value > TIMEOUT }
        return host == self || now - hostSeen <= TIMEOUT
    }

    fun accepts(packet: CalibrationSignal) = host != self && packet.sender == host && packet.host == host &&
        packet.step in 1..CalibrationSignal.BASELINE && self in packet.slots

    companion object {
        const val TIMEOUT = 5_000L
    }
}

/** Session-local IDs only. Ordered slots identify the speakers in the microphone trace. */
internal data class CalibrationSignal(
    val sender: Int,
    val host: Int = sender,
    val step: Int = 0,
    val millis: Int = 0,
    val slots: Map<Int, Int> = emptyMap(),
    val replies: Map<Int, Int> = emptyMap(),
    val before: Int = 0,
    val after: Int = 0,
    val age: Int = 0,
    val name: String = "",
    val count: Int = 0,
    val gains: Map<Int, Int> = emptyMap(),
) {
    val invitation get() = step == 0 && sender == host

    fun encode(): ByteArray {
        if (step == 0) {
            val label = name.utf8Prefix(96).trim().encodeToByteArray()
            return ByteBuffer.allocate(HEADER + label.size).apply {
                putInt(sender).putInt(host).put(LOBBY).putInt(age)
                put(count.toByte()).put(label.size.toByte()).put(label)
            }.array()
        }
        return ByteBuffer.allocate(HEADER + slots.size * SLOT).apply {
            putInt(sender).putInt(host).put(step.toByte()).putShort(millis.toShort())
            if (step == RESULT) putShort(before.toShort()).putShort(after.toShort())
            else putInt(age)
            for ((id, frames) in slots) {
                putInt(id).putShort(frames.toShort()).putShort((replies[id] ?: -1).toShort())
                put((gains[id] ?: 0).toByte())
            }
        }.array()
    }

    companion object {
        const val LEVEL_CHECKS = 2
        const val RUNS = 5
        const val BASELINE = LEVEL_CHECKS + RUNS
        const val RESULT = BASELINE + RUNS + 1
        const val FAILED = RESULT + 1
        // Distinct from the former step-zero election packets.
        private const val LOBBY: Byte = 15
        const val CANCELLED = 16
        private const val HEADER = 15
        private const val SLOT = 9

        fun decode(bytes: ByteArray): CalibrationSignal? {
            val n = bytes.size - HEADER
            if (n !in 0..LogoSignal.MAX_REPLIES * SLOT) return null
            val buf = ByteBuffer.wrap(bytes)
            val sender = buf.int
            val host = buf.int
            val step = buf.get().toInt()
            if (sender <= 0 || host <= 0) return null
            if (step == LOBBY.toInt()) {
                val age = buf.int
                val count = buf.get().toInt()
                if (age < 0 || n !in 0..96 || buf.get().toInt() != n) return null
                val name = bytes.decodeToString(HEADER)
                if (sender == host) {
                    if (count !in 1..LogoSignal.MAX_REPLIES + 1 || name.isBlank() ||
                        name != name.displayName() || !name.encodeToByteArray().contentEquals(bytes.copyOfRange(HEADER, bytes.size))) return null
                } else if (age != 0 || count != 0 || n != 0) return null
                return CalibrationSignal(sender, host, age = age, name = name, count = count)
            }
            if ((step !in 1..FAILED && step != CANCELLED) || n % SLOT != 0) return null
            val millis = buf.short.toInt()
            val age = if (step == RESULT) 0 else buf.int
            val before = if (step == RESULT) buf.short.toInt() else 0
            val after = if (step == RESULT) buf.short.toInt() else 0
            if (age < 0) return null
            if ((sender == host) != (n > 0) || millis !in 0..LogoSignal.LEAD) return null
            if (before !in 0..2 * SpeakerTest.LIMIT || after !in 0..2 * SpeakerTest.LIMIT) return null
            val slots = linkedMapOf<Int, Int>()
            val replies = mutableMapOf<Int, Int>()
            val gains = mutableMapOf<Int, Int>()
            while (buf.hasRemaining()) {
                val key = buf.int
                val frames = buf.short.toInt()
                val reply = buf.short.toInt()
                val gain = buf.get().toInt()
                if (key <= 0 || key == host || key in slots || frames !in -SpeakerTest.LIMIT..SpeakerTest.LIMIT ||
                    reply !in -1..LogoSignal.LEAD || gain !in 0..100) return null
                slots[key] = frames
                if (reply >= 0) replies[key] = reply
                if (gain != 0) gains[key] = gain
            }
            return CalibrationSignal(sender, host, step, millis, slots, replies, before, after, age, gains = gains)
        }
    }
}
