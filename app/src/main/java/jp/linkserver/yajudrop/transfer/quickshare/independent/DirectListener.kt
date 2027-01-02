package jp.linkserver.yajudrop.transfer.quickshare.independent

import jp.linkserver.yajudrop.transfer.quickshare.linkTrace
import jp.linkserver.yajudrop.transfer.quickshare.listenIPv6
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.Inet6Address
import java.net.Inet4Address
import java.net.ServerSocket
import java.net.Socket

// Both addresses must belong to the P2P interface and use the same port.
// Keep ordinary sockets so a blocking read cannot delay a concurrent write.
internal suspend fun withDirectClient(
    local: Inet4Address,
    offer: suspend (Int, Inet6Address?) -> Unit,
    connected: suspend (Socket) -> Unit,
) {
    ServerSocket(0, 1, local).use { v4 ->
        v4.listenIPv6().use { v6 ->
            linkTrace { "independent Direct listening ipv6=${v6 != null}" }
            offer(v4.localPort, v6?.inetAddress as? Inet6Address)
            coroutineScope {
                val clients = Channel<Socket>(1, onUndeliveredElement = { it.close() })
                val listeners = listOfNotNull(v4, v6)
                for (listener in listeners) launch(Dispatchers.IO) {
                    val socket = try {
                        listener.soTimeout = 12000
                        listener.accept()
                    } catch (e: IOException) {
                        if (listener.isClosed) return@launch
                        throw e
                    }
                    if (clients.trySend(socket).isFailure) socket.close()
                }
                // Close both listeners after the first accept or cancellation.
                // A simultaneous second connection is closed by the channel.
                val client = try {
                    clients.receive()
                } finally {
                    clients.cancel()
                    listeners.forEach { it.close() }
                }
                client.use { connected(it) }
            }
        }
    }
}
