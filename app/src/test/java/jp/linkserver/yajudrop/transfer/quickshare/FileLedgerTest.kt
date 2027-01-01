package jp.linkserver.yajudrop.transfer.quickshare

import jp.linkserver.yajudrop.transfer.TransferStopped
import org.junit.Assert.*
import org.junit.Test

class FileLedgerTest {
    private val files = ShareFrame.Introduction(listOf(
        ShareFile(51L, "first", 12L, "application/octet-stream"),
        ShareFile(-9L, "second", 0L, "text/plain"),
        ShareFile(Long.MIN_VALUE, "third", 1L shl 33, "image/png"),
    ))

    @Test fun onlyTheFirstBytesOfAGeneratedPngHaveExtraTime() {
        val png = ShareFile(1, "YajuDrop-1234abcd.png", 8192L * 10000, "image/png")
        fun limit(vararg items: ShareFile) = ShareFrame.Introduction(items.toList()).idleLimitMs(0)
        assertEquals(130_000L, limit(png))
        assertEquals(420_000L, limit(png.copy(size = 1L shl 34)))
        assertEquals(120_000L, limit(png.copy(name = "photo.png")))
        assertEquals(120_000L, limit(png, png.copy(payloadId = 2)))
        assertEquals(120_000L, ShareFrame.Introduction(listOf(png)).idleLimitMs(1))
    }

    @Test fun reportsActualAggregateAndRequiresAllSuccessEvents() {
        val ledger = FileLedger(files)
        ledger.file(51)
        ledger.update(51, 8, 12, false)
        ledger.update(51, 3, 12, false)
        ledger.update(-9, 0, 0, true)
        assertEquals(8L, ledger.transferred)
        ledger.update(51, 12, 12, true)
        ledger.file(Long.MIN_VALUE)
        ledger.update(Long.MIN_VALUE, 1L shl 33, 1L shl 33, false)
        assertEquals(ledger.total, ledger.transferred)
        assertFalse(ledger.complete)
        ledger.update(Long.MIN_VALUE, 1L shl 33, 1L shl 33, true)
        assertFalse(ledger.complete)
        ledger.file(-9)
        assertTrue(ledger.complete)
    }

    @Test fun unexpectedDuplicateTruncatedOrOversizedFilesFail() {
        val ledger = FileLedger(files)
        ledger.file(51)
        assertThrows(TransferStopped::class.java) { ledger.file(51) }
        assertThrows(TransferStopped::class.java) { ledger.file(3) }
        assertThrows(TransferStopped::class.java) { ledger.update(51, 11, 12, true) }
        assertThrows(TransferStopped::class.java) { ledger.update(51, 12, 13, false) }
        assertThrows(TransferStopped::class.java) { ledger.update(51, -1, 12, false) }
        assertThrows(TransferStopped::class.java) { ledger.update(51, 13, 12, true) }
        assertFalse(ledger.complete)
    }
}
