package jp.linkserver.yajudrop.transfer.quickshare

import org.junit.Assert.*
import org.junit.Test

class InvitationBurstsTest {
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
