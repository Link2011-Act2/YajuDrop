package jp.linkserver.yajudrop.transfer.lan

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.*
import android.net.NetworkRequest
import android.os.Build
import java.net.InetAddress

/** Socket routing and the advertised IPv4 address must come from the same network. */
internal data class LanLink(val network: Network, val address: InetAddress, val wifi: Boolean, val vpn: Network?)

// A VPN can inherit TRANSPORT_WIFI while advertising a tunnel address.
internal fun hasLocalTransport(has: (Int) -> Boolean) =
    !has(TRANSPORT_VPN) && (has(TRANSPORT_WIFI) || has(TRANSPORT_ETHERNET) ||
        has(TRANSPORT_BLUETOOTH) || has(TRANSPORT_WIFI_AWARE) ||
        (Build.VERSION.SDK_INT >= 31 && has(TRANSPORT_USB)))

internal fun lanRequest(): NetworkRequest = NetworkRequest.Builder()
    .removeCapability(NET_CAPABILITY_NOT_VPN)
    .addTransportType(TRANSPORT_VPN)
    .addTransportType(TRANSPORT_WIFI)
    .addTransportType(TRANSPORT_ETHERNET)
    .addTransportType(TRANSPORT_BLUETOOTH)
    .addTransportType(TRANSPORT_WIFI_AWARE)
    .apply { if (Build.VERSION.SDK_INT >= 31) addTransportType(TRANSPORT_USB) }
    .build()

/** One ordered callback observes available LANs even when a VPN is the default. */
internal class LanNetworks(private val changed: (LanLink?) -> Unit) : ConnectivityManager.NetworkCallback() {
    private class Candidate {
        var caps: NetworkCapabilities? = null
        var address: InetAddress? = null
        var blocked = false
    }

    private val links = linkedMapOf<Network, Candidate>()

    override fun onAvailable(network: Network) {
        links[network] = Candidate()
    }

    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
        links[network]?.caps = networkCapabilities
        publish()
    }

    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
        links[network]?.address = linkProperties.linkAddresses.firstOrNull {
            it.address.isLocal() && !it.address.isLoopbackAddress
        }?.address
        publish()
    }

    override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
        links[network]?.blocked = blocked
        publish()
    }

    override fun onLost(network: Network) {
        links.remove(network)
        publish()
    }

    private fun publish() {
        // Recreate sockets when VPN routing changes even if the Wi-Fi IP stays the same.
        val vpn = links.entries.firstOrNull { it.value.caps?.hasTransport(TRANSPORT_VPN) == true }?.key
        val candidates = links.mapNotNull { (network, link) ->
            val caps = link.caps ?: return@mapNotNull null
            val address = link.address ?: return@mapNotNull null
            if (link.blocked || !hasLocalTransport(caps::hasTransport) ||
                caps.hasCapability(NET_CAPABILITY_WIFI_P2P)) return@mapNotNull null
            LanLink(network, address, caps.hasTransport(TRANSPORT_WIFI), vpn)
        }
        changed(candidates.firstOrNull { it.wifi } ?: candidates.firstOrNull())
    }
}
