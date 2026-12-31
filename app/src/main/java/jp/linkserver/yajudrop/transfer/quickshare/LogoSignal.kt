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

    companion object {
        const val LEAD = 2_200
        const val MAX_REPLIES = 24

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
