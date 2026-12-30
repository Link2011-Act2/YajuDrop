package jp.linkserver.yajudrop.transfer.lan

import android.net.NetworkCapabilities.*
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanLinkTest {
    private fun eligible(vararg transports: Int) = hasLocalTransport { it in transports }

    @Test fun mobileAddressIsNotALan() {
        assertFalse(eligible())
        assertFalse(eligible(TRANSPORT_CELLULAR))
        assertFalse(eligible(TRANSPORT_SATELLITE))
    }

    @Test fun multiTransportNetworksKeepTheirLocalRoute() {
        assertTrue(eligible(TRANSPORT_WIFI))
        assertTrue(eligible(TRANSPORT_ETHERNET))
        assertTrue(eligible(TRANSPORT_BLUETOOTH))
        assertTrue(eligible(TRANSPORT_WIFI_AWARE))
        assertTrue(eligible(TRANSPORT_WIFI, TRANSPORT_CELLULAR))
    }

    @Test fun aTunnelIsNotThePhysicalLanEvenWhenItInheritsWifi() {
        assertFalse(eligible(TRANSPORT_VPN))
        assertFalse(eligible(TRANSPORT_CELLULAR, TRANSPORT_VPN))
        assertFalse(eligible(TRANSPORT_WIFI, TRANSPORT_VPN))
        assertFalse(eligible(TRANSPORT_CELLULAR, TRANSPORT_WIFI, TRANSPORT_VPN))
    }
}
