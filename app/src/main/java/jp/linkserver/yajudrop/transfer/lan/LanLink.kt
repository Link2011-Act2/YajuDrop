package jp.linkserver.yajudrop.transfer.lan

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.*
import android.os.Build
import java.net.InetAddress

/** Socket routing and the advertised IPv4 address must come from the same network. */
internal data class LanLink(val network: Network, val address: InetAddress, val wifi: Boolean)

// Mobile carriers can assign private IPv4 addresses too. A VPN may report several
// transports at once, so an underlying cellular connection is not a veto.
internal fun hasLocalTransport(has: (Int) -> Boolean) =
    has(TRANSPORT_WIFI) || has(TRANSPORT_ETHERNET) || has(TRANSPORT_VPN) ||
        has(TRANSPORT_BLUETOOTH) || has(TRANSPORT_WIFI_AWARE) ||
        (Build.VERSION.SDK_INT >= 31 && has(TRANSPORT_USB))

/**
 * NetworkCallback is ordered on ConnectivityManager's handler. Wait for the properties
 * of the new default instead of querying activeNetwork during a Quick Share handover.
 */
internal class LanNetworks(private val changed: (LanLink?) -> Unit) : ConnectivityManager.NetworkCallback() {
    private var current: Network? = null
    private var capabilities: NetworkCapabilities? = null
    private var properties: LinkProperties? = null

    override fun onAvailable(network: Network) {
        current = network
        capabilities = null
        properties = null
    }

    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
        if (network != current) return
        capabilities = networkCapabilities
        publish(network)
    }

    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
        if (network != current) return
        properties = linkProperties
        publish(network)
    }

    override fun onLost(network: Network) {
        if (network != current) return
        current = null
        capabilities = null
        properties = null
        changed(null)
    }

    private fun publish(network: Network) {
        val caps = capabilities ?: return
        val links = properties ?: return
        val address = links.linkAddresses.firstOrNull { it.address.isLocal() && !it.address.isLoopbackAddress }
        changed(if (address != null && hasLocalTransport(caps::hasTransport)) {
            LanLink(network, address.address, caps.hasTransport(TRANSPORT_WIFI))
        } else null)
    }
}
