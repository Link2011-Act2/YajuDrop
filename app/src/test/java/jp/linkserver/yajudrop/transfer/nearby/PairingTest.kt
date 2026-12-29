package jp.linkserver.yajudrop.transfer.nearby

import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import jp.linkserver.yajudrop.container.InvalidContainer
import jp.linkserver.yajudrop.transfer.Rejected
import jp.linkserver.yajudrop.transfer.TransferStopped
import jp.linkserver.yajudrop.transfer.connectionFailure
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException
import java.util.UUID

class PairingTest {
    private val meta = Envelope(UUID.randomUUID().toString(), Long.MIN_VALUE, 123, "yaju")

    @Test fun radioFailuresDoNotImplyTheRecipientDeclined() {
        assertTrue(connectionFailure(ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED) is Rejected)
        assertTrue(connectionFailure(ConnectionsStatusCodes.STATUS_ENDPOINT_UNKNOWN) is TransferStopped)
        assertTrue(connectionFailure(ConnectionsStatusCodes.STATUS_ERROR) is TransferStopped)
        assertTrue(connectionFailure(CommonStatusCodes.TIMEOUT) is SocketTimeoutException)
    }

    @Test fun allOrdersWaitForFileSuccessAndMetadata() {
        assertEquals(meta, Envelope.parse(meta.bytes()))
        listOf("mfs","msf","fsm","fms","smf","sfm").forEach { order ->
            val gate = Pairing()
            order.forEachIndexed { index, action ->
                val result = when (action) {
                    'm' -> gate.metadata(meta)
                    'f' -> gate.file(meta.payload)
                    else -> gate.completed(meta.payload, meta.size)
                }
                assertEquals(if (index == 2) meta else null, result)
            }
        }
    }

    @Test fun rejectDuplicatesUnrelatedPayloadsAndIncorrectSizes() {
        val gate = Pairing().apply { metadata(meta) }
        assertThrows(InvalidContainer::class.java) { gate.metadata(meta) }
        assertThrows(InvalidContainer::class.java) { gate.file(34) }
        assertThrows(InvalidContainer::class.java) {
            Pairing().apply { metadata(meta); completed(meta.payload, 1) }
        }
    }
}
