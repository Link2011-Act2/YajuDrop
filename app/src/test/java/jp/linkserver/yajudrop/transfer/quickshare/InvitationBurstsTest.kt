package jp.linkserver.yajudrop.transfer.quickshare

import org.junit.Assert.*
import org.junit.Test

class InvitationBurstsTest {
    @Test fun silentFastInitiationNamesNoDeviceAndRotatesItsIdentifier() {
        val frame = FastInitBeacon.silent()
        assertEquals(24, frame.size)
        assertTrue(FastInitBeacon.matches(frame))
        assertArrayEquals(byteArrayOf(0xfc.toByte(), 0x12, 0x8e.toByte(), 4, 0), frame.copyOf(5))
        assertArrayEquals(ByteArray(9), frame.copyOfRange(5, 14))
        assertEquals(0, frame.last().toInt())
        assertFalse(frame.copyOfRange(14, 23).contentEquals(FastInitBeacon.silent().copyOfRange(14, 23)))
        for (size in 0..4) assertFalse(FastInitBeacon.matches(frame.copyOf(size)))
        assertFalse(FastInitBeacon.matches(frame.copyOf().also { it[2] = 0 }))
        assertTrue(FastInitBeacon.matches(frame.copyOf().also { it[3] = 0 }))
    }

    @Test fun continuousFastPairAnnouncementsNeverCauseAnAdvertisingLoop() {
        val bursts = InvitationBursts()
        assertTrue(bursts.detect(1000))
        for (t in 1001L..121000L step 400L) assertFalse(bursts.detect(t))
        assertTrue(bursts.detect(150000))
    }

    @Test fun briefSignalLossIsNotANewSession() {
        val bursts = InvitationBursts()
        assertTrue(bursts.detect(0))
        assertFalse(bursts.detect(10_000))
        assertFalse(bursts.detect(20_100))
        assertTrue(bursts.detect(40_000))
        assertFalse(bursts.detect(53_000))
    }
}
