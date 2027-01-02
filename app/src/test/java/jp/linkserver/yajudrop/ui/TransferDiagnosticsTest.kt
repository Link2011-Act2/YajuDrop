package jp.linkserver.yajudrop.ui

import android.net.wifi.ScanResult
import org.junit.Assert.*
import org.junit.Test

class TransferDiagnosticsTest {
    @Test fun channelNumbersFollowTheActiveFrequency() {
        assertEquals(1, channelNumber(2412))
        assertEquals(6, channelNumber(2437))
        assertEquals(14, channelNumber(2484))
        assertEquals(48, channelNumber(5240))
        assertEquals(100, channelNumber(5500))
        assertEquals(1, channelNumber(5955))
        assertNull(channelNumber(0))
        assertNull(channelNumber(5241))
    }

    @Test fun absentWidthIsNotTwentyMHz() {
        assertNull(channelWidth(null))
        assertNull(channelWidth(-1))
        assertEquals("20 MHz", channelWidth(ScanResult.CHANNEL_WIDTH_20MHZ))
        assertEquals("80 MHz", channelWidth(ScanResult.CHANNEL_WIDTH_80MHZ))
        assertEquals("80+80 MHz", channelWidth(ScanResult.CHANNEL_WIDTH_80MHZ_PLUS_MHZ))
    }
}
