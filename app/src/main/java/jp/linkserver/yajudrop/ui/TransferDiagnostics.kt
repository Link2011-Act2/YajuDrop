package jp.linkserver.yajudrop.ui

import android.annotation.SuppressLint
import android.net.ConnectivityManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.YajuDrop
import jp.linkserver.yajudrop.session.Frame
import jp.linkserver.yajudrop.transfer.Route
import jp.linkserver.yajudrop.transfer.TransferMedium
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import jp.linkserver.yajudrop.transfer.TransferLink

@SuppressLint("MissingPermission")
private class WidthScan(private val context: android.content.Context) {
    private val wifi = context.getSystemService(android.net.wifi.WifiManager::class.java)
    private var cached: Int? = null
    private var requested = false

    @Suppress("DEPRECATION")
    fun lookup(frequency: Int, group: String? = null): Int? {
        cached?.let { return it }
        if (wifi == null || frequency <= 0 || context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) return null
        return try {
            val bssid = if (group == null) wifi.connectionInfo?.bssid else null
            if (group == null && (bssid == null || bssid == "02:00:00:00:00:00")) return null
            val now = android.os.SystemClock.elapsedRealtime()
            val match = wifi.scanResults.singleOrNull {
                it.frequency == frequency && now - it.timestamp / 1000 in 0L..30000L &&
                    if (group != null) it.SSID == group else it.BSSID == bssid
            }
            if (match == null && !requested) {
                requested = true
                wifi.startScan()
            }
            match?.channelWidth?.takeIf { channelWidth(it) != null }?.also { cached = it }
        } catch (_: SecurityException) {
            null
        }
    }
}

internal fun channelWidth(code: Int?): String? = when (code) {
    ScanResult.CHANNEL_WIDTH_20MHZ -> "20 MHz"
    ScanResult.CHANNEL_WIDTH_40MHZ -> "40 MHz"
    ScanResult.CHANNEL_WIDTH_80MHZ -> "80 MHz"
    ScanResult.CHANNEL_WIDTH_160MHZ -> "160 MHz"
    ScanResult.CHANNEL_WIDTH_80MHZ_PLUS_MHZ -> "80+80 MHz"
    ScanResult.CHANNEL_WIDTH_320MHZ -> "320 MHz"
    else -> null
}

internal fun channelNumber(mhz: Int): Int? = when {
    mhz == 2484 -> 14
    mhz in 2412..2472 && (mhz - 2407) % 5 == 0 -> (mhz - 2407) / 5
    mhz in 5005..5895 && mhz % 5 == 0 -> (mhz - 5000) / 5
    mhz == 5935 -> 2
    mhz in 5955..7115 && mhz % 5 == 0 -> (mhz - 5950) / 5
    else -> null
}

// WifiInfo describes the station, even when the payload is using Wi-Fi Direct.
// Prefer negotiated width. Mark the matching group’s advertised width as approximate.
@SuppressLint("MissingPermission")
@Composable
internal fun directWidth(app: YajuDrop, frequency: Int, link: TransferLink): String? {
    if (Build.VERSION.SDK_INT < 29) return null
    val width by produceState<String?>(null, frequency, link) {
        val report = link.widthReport
        if (link.groupOwner == true && report != null) launch {
            val received = channelWidth(report.exchange(null))
            if (received != null && value == null) value = "≈$received"
        }
        var sent = false
        val scan = WidthScan(app)
        val manager = app.getSystemService(WifiP2pManager::class.java) ?: return@produceState
        try {
            manager.initialize(app, app.mainLooper, null)?.use { channel ->
                while (true) {
                    manager.requestGroupInfo(channel) { group ->
                        if (group == null || group.frequency != frequency) return@requestGroupInfo
                        val info = if (Build.VERSION.SDK_INT < 37) null else if (group.isGroupOwner)
                            group.clientList.singleOrNull()?.wifiP2pConnectionInfo
                        else group.wifiP2pGroupClientConnectionInfo
                        val actual = channelWidth(info?.channelWidth)
                        if (actual != null) value = actual
                        if (!group.isGroupOwner && !sent) {
                            val code = if (actual != null) info?.channelWidth else scan.lookup(frequency, group.networkName)
                            if (code != null) {
                                if (actual == null) value = "≈${channelWidth(code)}"
                                sent = true
                                if (report != null) launch { report.exchange(code) }
                            }
                        }
                    }
                    delay(2000)
                }
            }
        } catch (_: SecurityException) {
            // Diagnostics never request additional permissions.
        } catch (_: UnsupportedOperationException) {
            // Some vendor implementations only expose the group frequency.
        }
    }
    return width
}

@Composable
internal fun TransferDiagnostics(app: YajuDrop, frame: Frame, modifier: Modifier) {
    val link = frame.transferLink
    val route = frame.route?.let { stringResource(it.titleRes) }
    val network = if (frame.route == Route.LAN) app.hub.lanNetwork else null
    val wifi by produceState<WifiInfo?>(null, network) {
        if (network == null) return@produceState
        val manager = app.getSystemService(ConnectivityManager::class.java)
        while (true) {
            value = manager.getNetworkCapabilities(network)?.transportInfo as? WifiInfo
            delay(2000)
        }
    }
    val medium = when (link?.medium) {
        TransferMedium.DIRECT -> "Wi-Fi Direct"
        TransferMedium.BLUETOOTH -> "Bluetooth"
        TransferMedium.BLE -> "BLE"
        TransferMedium.LAN -> "LAN"
        null -> if (wifi != null) "Wi-Fi" else null
    }
    val ip = link?.ipv6?.let { if (it) "IPv6" else "IPv4" }
    val role = link?.groupOwner?.let { stringResource(if (it) R.string.direct_owner else R.string.direct_client) }
    val title = listOfNotNull(route, medium, role, ip).joinToString(" · ")
    if (title.isEmpty()) return
    val frequency = link?.frequency ?: wifi?.frequency ?: 0
    val width = when {
        link?.medium == TransferMedium.DIRECT -> directWidth(app, frequency, link)
        network != null && frequency > 0 -> produceState<String?>(null, network, frequency) {
            val scan = WidthScan(app)
            while (value == null) {
                value = channelWidth(scan.lookup(frequency))?.let { "≈$it" }
                delay(2000)
            }
        }.value
        else -> null
    }
    val detail = if (frequency > 0) {
        val channel = channelNumber(frequency)?.let { "ch $it" }
        val bandwidth = stringResource(R.string.transfer_width, width ?: "—")
        listOfNotNull("$frequency MHz", channel, bandwidth).joinToString(" · ")
    } else null
    Surface(modifier, shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Text(listOfNotNull(title, detail).joinToString("\n"), Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.End)
    }
}
