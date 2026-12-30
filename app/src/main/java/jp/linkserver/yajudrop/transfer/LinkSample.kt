package jp.linkserver.yajudrop.transfer

import kotlinx.coroutines.CompletableDeferred
import java.security.SecureRandom
import java.util.Base64

/** One small, fixed-size upload. Echo just the random suffix, never any file data. */
internal object LinkSample {
    const val SIZE = 24 * 1024
    private val prefix = "YJD-PROBE-1".encodeToByteArray()
    private const val ACK = "YJD-ACK-1"
    fun ack(id: String) = (ACK + id).encodeToByteArray()
    fun isAck(bytes: ByteArray) = bytes.size == ACK.length + 24 && bytes.decodeToString().startsWith(ACK)
    fun ackId(bytes: ByteArray) = bytes.decodeToString().drop(ACK.length)

    private val random = SecureRandom()

    fun packet() = ByteArray(SIZE).also {
        random.nextBytes(it)
        prefix.copyInto(it)
    }
    fun isRequest(bytes: ByteArray) = bytes.size == SIZE && prefix.indices.all { bytes[it] == prefix[it] }
    fun id(packet: ByteArray): String = Base64.getEncoder().encodeToString(packet.copyOfRange(SIZE - 16, SIZE))
}

internal class QuickTrial {
    val elapsed = CompletableDeferred<Long?>()
    val selected = CompletableDeferred<Unit>()
}
