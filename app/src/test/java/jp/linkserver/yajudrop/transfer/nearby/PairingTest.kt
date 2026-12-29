package jp.linkserver.yajudrop.transfer.nearby

import jp.linkserver.yajudrop.container.InvalidContainer
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class PairingTest {
    private val meta = Envelope(UUID.randomUUID().toString(), Long.MIN_VALUE, 123, "yaju")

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
