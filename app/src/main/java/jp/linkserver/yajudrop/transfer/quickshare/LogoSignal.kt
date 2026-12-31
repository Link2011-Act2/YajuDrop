package jp.linkserver.yajudrop.transfer.quickshare

import java.nio.ByteBuffer
import java.util.Base64

/** Countdown from the initiator, or elapsed time since the first scan from a follower. */
internal data class LogoSignal(
    val token: Int,
    val millis: Int,
    val probe: Int = 0,
    val replies: Map<Int, Int> = emptyMap(),
) {
    fun encode(id: String): ByteArray = ByteBuffer.allocate(26 + replies.size * 6).apply {
        put(Base64.getUrlDecoder().decode(id))
        putInt(token)
        putShort(millis.toShort())
        putInt(probe)
        replies.forEach { (key, time) -> putInt(key).putShort(time.toShort()) }
    }.array()

    // A non-connectable legacy packet has 13 bytes left after the service UUID.
    // Use the same seven ID bytes as the discovery scan response.
    fun countdown(id: String): ByteArray = ByteBuffer.allocate(13).apply {
        require(probe == 0)
        put(Base64.getUrlDecoder().decode(id), 9, 7)
        putInt(token)
        putShort(millis.toShort())
    }.array()

    companion object {
        const val LEAD = 2_200
        const val MAX_REPLIES = 24

        fun fromPeer(bytes: ByteArray, peers: Set<String>): LogoSignal? {
            if (bytes.size != 13) {
                val (id, signal) = decode(bytes) ?: return null
                return signal.takeIf { id in peers }
            }
            // A short packet can never introduce a peer, carry a reply or select
            // between two known IDs with the same suffix.
            peers.singleOrNull { id ->
                val raw = Base64.getUrlDecoder().decode(id)
                (0..6).all { bytes[it] == raw[it + 9] }
            } ?: return null
            val buffer = ByteBuffer.wrap(bytes, 7, 6)
            val token = buffer.int
            val millis = buffer.short.toInt()
            return if (millis in 1..LEAD) LogoSignal(token, millis) else null
        }

        fun decode(bytes: ByteArray): Pair<String, LogoSignal>? {
            if (bytes.size !in 26..26 + MAX_REPLIES * 6 || (bytes.size - 26) % 6 != 0) return null
            val id = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.copyOf(16))
            val buffer = ByteBuffer.wrap(bytes, 16, bytes.size - 16)
            val token = buffer.int
            val millis = buffer.short.toInt()
            val probe = buffer.int
            if (millis !in 0..LEAD || probe != 0 && buffer.hasRemaining()) return null
            val replies = buildMap {
                while (buffer.hasRemaining()) {
                    val key = buffer.int
                    val time = buffer.short.toInt()
                    if (key == 0 || time !in 0..LEAD || put(key, time) != null) return null
                }
            }
            return id to LogoSignal(token, millis, probe, replies)
        }
    }
}
