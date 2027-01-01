package jp.linkserver.yajudrop.transfer.quickshare

import jp.linkserver.yajudrop.data.utf8Prefix
import jp.linkserver.yajudrop.session.SpeakerTest
import jp.linkserver.yajudrop.session.AcousticRanging
import jp.linkserver.yajudrop.session.SpeakerLayout
import jp.linkserver.yajudrop.transfer.displayName
import java.nio.ByteBuffer
import java.util.Base64

/** A home-screen participant is bound to the invitation they accepted. */
internal class CalibrationLobby(private val self: Int, private val opened: Long, invitedBy: Int? = null,
    val advanced: Boolean = false) {
    var host = invitedBy ?: self
        private set
    private val joined = linkedMapOf<Int, Long>()
    private val labels = mutableMapOf<Int, String>()
    val names get() = peers.map { labels.getValue(it) }
    private val departed = mutableSetOf<Int>()
    private var hostSeen = opened
    private var hostCount = 1
    val peers get() = joined.keys.toList()
    val count get() = if (host == self) joined.size + 1 else maxOf(2, hostCount)
    val canStart get() = host == self && joined.isNotEmpty()

    fun announcement(now: Long, name: String) = if (self == host)
        CalibrationSignal(self, age = (now - opened).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            name = name, count = count, advanced = advanced)
    else CalibrationSignal(self, host, name = if (advanced) name else "", advanced = advanced)

    fun see(packet: CalibrationSignal, scanned: Long) {
        if (packet.sender == self || packet.advanced != advanced) return
        if (packet.step == CalibrationSignal.CANCELLED && packet.host == self && joined.remove(packet.sender) != null) {
            departed += packet.sender
            labels.remove(packet.sender)
        }
        if (packet.step != 0 || packet.sender in departed) return
        if (packet.invitation) {
            // Two users may independently open Settings. Compare elapsed durations,
            // never wall clocks. Only use an ID to settle a near-simultaneous open.
            if (host == self) {
                val earlierBy = packet.age - (scanned - opened)
                if (earlierBy < -100 || earlierBy <= 100 && packet.sender > self) return
                host = packet.sender
                joined.clear()
                labels.clear()
            }
            if (packet.sender == host && scanned >= hostSeen) {
                hostSeen = scanned
                hostCount = packet.count
            }
        } else if (host == self && packet.host == self &&
            (packet.sender in joined || joined.size + 1 < packet.capacity)) {
            joined[packet.sender] = maxOf(scanned, joined[packet.sender] ?: 0L)
            labels[packet.sender] = packet.name
        }
    }

    // A guest can miss the first READY before the socket endpoint is known.
    fun awaitingHost(now: Long) = host != self && now - hostSeen > 8_000

    fun active(now: Long): Boolean {
        joined.entries.removeAll { now - it.value > JOIN_GRACE }
        labels.keys.retainAll(joined.keys)
        return host == self || now - hostSeen <= JOIN_GRACE
    }

    fun accepts(packet: CalibrationSignal) = host != self && packet.sender == host && packet.host == host &&
        packet.step == 1 && packet.phase == CalibrationPhase.READY && packet.attempt > 0 &&
        packet.advanced == advanced && packet.slots[self] == 0 && self in packet.gains

    companion object {
        const val TIMEOUT = 5_000L
        const val JOIN_GRACE = 60_000L
    }
}

internal enum class CalibrationPhase { TONE, READY, POLL, PLAYED, MISSED, COMMIT, CLOSED }
internal data class CalibrationEndpoint(val discoveryId: String, val psm: Int)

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
    val phase: CalibrationPhase = CalibrationPhase.TONE,
    val attempt: Int = 0,
    val endpoint: CalibrationEndpoint? = null,
    val advanced: Boolean = false,
    val offsets: List<Int> = emptyList(),
    val layout: SpeakerLayout? = null,
) {
    val capacity get() = if (advanced) AcousticRanging.MAX_DEVICES else LogoSignal.MAX_REPLIES + 1
    val invitation get() = step == 0 && sender == host

    fun encode(): ByteArray {
        if (step == 0) {
            val label = name.utf8Prefix(96).trim().encodeToByteArray()
            return ByteBuffer.allocate(HEADER + label.size).apply {
                putInt(sender).putInt(host).put(if (advanced) RANGE_LOBBY else LOBBY).putInt(age)
                put(count.toByte()).put(label.size.toByte()).put(label)
            }.array()
        }
        val extra = when {
            !advanced -> byteArrayOf()
            step == RESULT && sender == host -> encodeLayout(checkNotNull(layout))
            phase == CalibrationPhase.PLAYED && sender != host ->
                ByteBuffer.allocate(1 + 2 * offsets.size).apply {
                    put(offsets.size.toByte())
                    offsets.forEach { putShort(it.toShort()) }
                }.array()
            else -> byteArrayOf()
        }
        return ByteBuffer.allocate(MEASUREMENT + extra.size + slots.size * SLOT + if (endpoint == null) 0 else 16).apply {
            putInt(sender).putInt(host).put((step + if (advanced) RANGE else 0).toByte()).putShort(millis.toShort())
            if (step == RESULT) putShort(before.toShort()).putShort(after.toShort())
            else putInt(age)
            put(phase.ordinal.toByte()).putInt(attempt).put((endpoint?.psm ?: 0).toByte())
            if (endpoint != null) put(Base64.getUrlDecoder().decode(endpoint.discoveryId))
            put(extra)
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
        // Distinct step codes keep old clients out of sessions that require microphone consent.
        private const val RANGE_LOBBY: Byte = 17
        private const val RANGE = 64
        const val CANCELLED = 16
        private const val HEADER = 15
        private const val MEASUREMENT = HEADER + 6
        private const val SLOT = 9

        // Leave room for the 128-bit service UUID and the optional L2CAP endpoint.
        fun nameBytes(n: Int) = minOf(24, (230 - MEASUREMENT - 16 - SLOT * (n - 1) - 1 - n * (n - 1)) / n - 1)

        private fun encodeLayout(layout: SpeakerLayout): ByteArray {
            val n = layout.names.size
            val labels = layout.names.map { it.utf8Prefix(nameBytes(n)).trim().encodeToByteArray() }
            return ByteBuffer.allocate(1 + labels.sumOf { 1 + it.size } + n * (n - 1)).apply {
                put(n.toByte())
                labels.forEach { put(it.size.toByte()).put(it) }
                layout.ranges.forEach { putShort(it.toShort()) }
            }.array()
        }

        private fun readLayout(buf: ByteBuffer): SpeakerLayout? {
            if (!buf.hasRemaining()) return null
            val n = buf.get().toInt()
            if (n !in 2..AcousticRanging.MAX_DEVICES) return null
            val names = List(n) {
                if (!buf.hasRemaining()) return null
                val size = buf.get().toInt()
                if (size !in 1..nameBytes(n) || size > buf.remaining()) return null
                val raw = ByteArray(size).also { buf.get(it) }
                val name = raw.decodeToString()
                if (name != name.displayName() || !raw.contentEquals(name.encodeToByteArray())) return null
                name
            }
            if (buf.remaining() != n * (n - 1) + (n - 1) * SLOT) return null
            return SpeakerLayout(names, List(n * (n - 1) / 2) { buf.short.toInt() and 65535 })
        }

        fun decode(bytes: ByteArray): CalibrationSignal? {
            if (bytes.size !in HEADER..MEASUREMENT + 16 + LogoSignal.MAX_REPLIES * SLOT) return null
            val buf = ByteBuffer.wrap(bytes)
            val sender = buf.int
            val host = buf.int
            val code = buf.get().toInt()
            val advanced = code == RANGE_LOBBY.toInt() || code >= RANGE
            val step = if (code >= RANGE) code - RANGE else code
            if (sender <= 0 || host <= 0) return null
            if (code == LOBBY.toInt() || code == RANGE_LOBBY.toInt()) {
                val n = bytes.size - HEADER
                val age = buf.int
                val count = buf.get().toInt()
                if (age < 0 || n !in 0..96 || buf.get().toInt() != n) return null
                val name = bytes.decodeToString(HEADER)
                val packet = CalibrationSignal(sender, host, age = age, name = name, count = count, advanced = advanced)
                if (sender == host && count !in 1..packet.capacity) return null
                if (sender != host && (age != 0 || count != 0 || !advanced && n != 0)) return null
                if ((sender == host || advanced) && (name.isBlank() || name != name.displayName() ||
                        !name.encodeToByteArray().contentEquals(bytes.copyOfRange(HEADER, bytes.size)))) return null
                return packet
            }
            if ((step !in 1..FAILED && step != CANCELLED) || bytes.size < MEASUREMENT) return null
            val millis = buf.short.toInt()
            val age = if (step == RESULT) 0 else buf.int
            val before = if (step == RESULT) buf.short.toInt() else 0
            val after = if (step == RESULT) buf.short.toInt() else 0
            val phase = CalibrationPhase.entries.getOrNull(buf.get().toInt()) ?: return null
            val attempt = buf.int
            val psm = buf.get().toInt() and 255
            val endpoint = if (psm == 0) null else {
                if (psm < 128 || sender != host || phase == CalibrationPhase.TONE || buf.remaining() < 16) return null
                CalibrationEndpoint(Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also { buf.get(it) }), psm)
            }
            val layout = if (advanced && step == RESULT && sender == host) readLayout(buf) ?: return null else null
            val offsets = if (advanced && phase == CalibrationPhase.PLAYED && sender != host) {
                if (!buf.hasRemaining()) return null
                val size = buf.get().toInt()
                if (size !in 0..AcousticRanging.MAX_DEVICES || buf.remaining() != size * 2) return null
                List(size) { buf.short.toInt() }.also { row ->
                    if (row.any { it !in -SpeakerTest.LIMIT..SpeakerTest.LIMIT } ||
                        row.isNotEmpty() && row.first() != 0) return null
                }
            } else emptyList()
            val n = buf.remaining()
            if (advanced && n > (AcousticRanging.MAX_DEVICES - 1) * SLOT) return null
            if (advanced && n > (AcousticRanging.MAX_DEVICES - 1) * SLOT) return null
            if (n % SLOT != 0 || n > LogoSignal.MAX_REPLIES * SLOT || age < 0 || attempt < 0) return null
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
            return CalibrationSignal(sender, host, step, millis, slots, replies, before, after, age,
                gains = gains, phase = phase, attempt = attempt, endpoint = endpoint,
                advanced = advanced, offsets = offsets, layout = layout)
        }
    }
}
