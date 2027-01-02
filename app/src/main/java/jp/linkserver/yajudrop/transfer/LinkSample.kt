package jp.linkserver.yajudrop.transfer

import kotlinx.coroutines.CompletableDeferred
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/** One small, fixed-size upload. Echo just the random suffix, never any file data. */
internal object LinkSample {
    const val SIZE = 24 * 1024
    const val BURST = 8 * SIZE
    const val WARMUP = 16 * 1024
    private val prefix = "YJD-PROBE-1".encodeToByteArray()
    private const val ACK = "YJD-ACK-1"
    fun ack(id: String) = (ACK + id).encodeToByteArray()
    fun isAck(bytes: ByteArray) = bytes.size == ACK.length + 24 && bytes.decodeToString().startsWith(ACK)
    fun ackId(bytes: ByteArray) = bytes.decodeToString().drop(ACK.length)

    private val random = SecureRandom()

    // A delayed reader can see an already buffered tail. Bound its rate by
    // the rate at which the sender actually fed the socket. Never add overlapping times.
    fun duration(tail: Long, elapsed: Long, written: Long, burst: Boolean): Long {
        if (tail !in 1..elapsed) return 0
        val fraction = if (burst) (BURST - SIZE).toDouble() / BURST else (SIZE - WARMUP).toDouble() / SIZE
        return maxOf(tail, (written.coerceIn(0, elapsed) * fraction).toLong())
    }

    fun packet() = ByteArray(SIZE).also {
        random.nextBytes(it)
        prefix.copyInto(it)
    }
    fun isRequest(bytes: ByteArray) = bytes.size == SIZE && prefix.indices.all { bytes[it] == prefix[it] }
    fun id(packet: ByteArray): String = Base64.getEncoder().encodeToString(packet.copyOfRange(SIZE - 16, SIZE))
}

internal data class LanSample(
    val nanos: Long,
    val tailNanos: Long = 0,
    val direct: Boolean? = null,
    val refine: (suspend () -> Long)? = null,
    val release: () -> Unit = {},
)

internal class QuickTrial {
    // null means the control channel ended before it was ready. No file
    // introduction can be written until the sender opens the selected gate.
    @Volatile var estimate: DirectEstimate? = null
    val opening = AtomicBoolean()
    val ready = CompletableDeferred<Boolean?>()
    val selected = CompletableDeferred<Unit>()
}
