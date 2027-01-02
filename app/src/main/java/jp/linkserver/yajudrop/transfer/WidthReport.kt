package jp.linkserver.yajudrop.transfer

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// Optional diagnostics only. Reuse the Direct endpoints over UDP, never the payload stream.
// A per-transfer tag represents one width code. Neither ticket nor network name is sent.
class WidthReport internal constructor(socket: Socket, ticket: ByteArray) {
    private val local = socket.localSocketAddress
    private val peer = socket.remoteSocketAddress
    private val key = SecretKeySpec(ticket, "HmacSHA256")

    internal suspend fun exchange(code: Int?): Int? = withContext(Dispatchers.IO) {
        try {
            val mac = Mac.getInstance("HmacSHA256").apply { init(key) }
            fun tag(width: Int) = mac.doFinal("YajuDrop/width/$width".encodeToByteArray())
            DatagramSocket(null).use { udp ->
                udp.bind(local)
                udp.connect(peer)
                if (code != null) {
                    val bytes = tag(code)
                    repeat(3) {
                        udp.send(DatagramPacket(bytes, bytes.size))
                        delay(300)
                    }
                } else {
                    udp.soTimeout = 500
                    val packet = DatagramPacket(ByteArray(mac.macLength + 1), mac.macLength + 1)
                    repeat(24) {
                        currentCoroutineContext().ensureActive()
                        packet.length = packet.data.size
                        try {
                            udp.receive(packet)
                        } catch (_: SocketTimeoutException) {
                            return@repeat
                        }
                        if (packet.length == mac.macLength) {
                            val bytes = packet.data.copyOf(packet.length)
                            (0..5).firstOrNull { MessageDigest.isEqual(bytes, tag(it)) }?.let { return@withContext it }
                        }
                    }
                }
            }
        } catch (_: IOException) {
            // A busy port or an older peer must not affect the transfer.
        } catch (_: SecurityException) {
            // Local network access may be restricted.
        }
        null
    }
}
