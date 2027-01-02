package jp.linkserver.yajudrop.transfer.quickshare

import android.annotation.SuppressLint
import android.content.Context
import android.net.NetworkInfo
import android.net.wifi.WifiManager
import android.net.wifi.p2p.*
import android.os.Build
import android.os.Looper
import kotlinx.coroutines.*
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

// Limit the performance lock to bulk transfers on platforms that still
// implement it. From API 34 this mode becomes a low-latency lock instead.
@Suppress("DEPRECATION")
internal fun Context.bulkWifiLock(bytes: Long): AutoCloseable? {
    if (bytes < 8L * 1024 * 1024 || Build.VERSION.SDK_INT >= 34) return null
    return try {
        applicationContext.getSystemService(WifiManager::class.java)
            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "YajuDrop:bulk")
            ?.apply { acquire() }?.let { lock -> AutoCloseable { lock.release() } }
    } catch (_: SecurityException) {
        null // The radio may still be usable without the optional lock.
    } catch (_: UnsupportedOperationException) {
        null
    } catch (_: IllegalStateException) {
        null
    }
}

private fun Inet4Address.directIPv6() = NetworkInterface.getByInetAddress(this)?.inetAddresses?.toList()
    ?.filterIsInstance<Inet6Address>()?.firstOrNull { it.isLinkLocalAddress && it.scopeId > 0 }

internal fun ServerSocket.listenIPv6(): ServerSocket? = try {
    (inetAddress as? Inet4Address)?.directIPv6()?.let { ServerSocket(localPort, 1, it) }
} catch (_: IOException) {
    null
}

internal class DirectGroup(val owner: Inet4Address, val local: Inet4Address, val frequency: Int) {
    val isOwner get() = local == owner

    // Once JOINED is sent the owner will only accept TLS retries on that listener.
    private var connectedPath: Pair<InetAddress, InetAddress>? = null

    private fun path(ipv6: Inet6Address?): Pair<InetAddress, InetAddress> {
        connectedPath?.let { return it }
        // IPv4 source binding can still select a VPN. Scope link-local addresses
        // to the newly formed group, never to an interface supplied by the peer.
        if (ipv6?.isLinkLocalAddress == true) local.directIPv6()?.let { source ->
            return source to Inet6Address.getByAddress(null, ipv6.address, source.scopeId)
        }
        return local to owner
    }

    // DHCP can publish an address before Android installs the route. Retry
    // connect only, never the authenticated transfer inside the block.
    suspend fun withOwnerSocket(port: Int, timeoutMs: Int = 600, ipv6: Inet6Address? = null,
        block: suspend (Socket) -> Unit) {
        for (attempt in 0..2) {
            Socket().use { socket ->
                try {
                    withContext(Dispatchers.IO) {
                        // The link-local address can change while Android finishes
                        // provisioning. Try the stable DHCP path first, then IPv6.
                        val path = path(if (attempt == 0) null else ipv6)
                        linkTrace { "Direct connect ipv6=${path.second is Inet6Address}" }
                        socket.bind(InetSocketAddress(path.first, 0))
                        socket.connect(InetSocketAddress(path.second, port), timeoutMs)
                        connectedPath = path
                    }
                } catch (e: IOException) {
                    if (attempt == 2) throw e
                    delay(150)
                    return@use
                }
                block(socket)
                return
            }
        }
    }
}

/** Wake a cold P2P interface during the PIN prompt. No group, connection
 * request or credentials until both users have accepted. */
@SuppressLint("MissingPermission")
internal fun Context.prepareRadio(scope: CoroutineScope): AutoCloseable? {
    val manager = getSystemService(WifiP2pManager::class.java) ?: return null
    val channel = runCatching { manager.initialize(applicationContext, Looper.getMainLooper(), null) }
        .getOrNull() ?: return null
    val warm = scope.launch {
        try {
            withTimeoutOrNull(2000) {
                val idle = CompletableDeferred<Boolean>()
                manager.requestGroupInfo(channel) { idle.complete(it == null) }
                if (!idle.await()) return@withTimeoutOrNull
                val started = CompletableDeferred<Boolean>()
                manager.discoverPeers(channel, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { started.complete(true) }
                    override fun onFailure(reason: Int) { started.complete(false) }
                })
                if (started.await()) {
                    manager.stopPeerDiscovery(channel, null)
                    linkTrace { "p2p radio ready" }
                }
            }
        } catch (e: RuntimeException) {
            currentCoroutineContext().ensureActive()
            linkTrace { "p2p warmup skipped type=${e.javaClass.simpleName}" }
        }
    }
    // Closing the last channel can tear the interface down again.
    return AutoCloseable {
        warm.cancel()
        channel.close()
    }
}

internal const val OWNED_GROUP = "ownedDirectGroup"

internal fun abandonedGroup(expected: String, current: String?, owner: Boolean, empty: Boolean) =
    owner && empty && current == expected && expected.matches(Regex("DIRECT-[0-9a-f]{16}"))

// Some Android stacks keep a group owner alive after process death.
// Only reclaim this interrupted session's own empty group at startup.
@SuppressLint("MissingPermission")
internal suspend fun Context.recoverDirectGroup(expected: String) {
    if (Build.VERSION.SDK_INT < 31) return
    try {
        val manager = getSystemService(WifiP2pManager::class.java) ?: return
        val channel = manager.initialize(applicationContext, Looper.getMainLooper(), null) ?: return
        try {
            withTimeoutOrNull(1500) {
                val result = CompletableDeferred<WifiP2pGroup?>()
                manager.requestGroupInfo(channel) { result.complete(it) }
                val group = result.await() ?: return@withTimeoutOrNull
                if (!abandonedGroup(expected, group.networkName, group.isGroupOwner, group.clientList.isEmpty()))
                    return@withTimeoutOrNull
                val released = CompletableDeferred<Unit>()
                manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { released.complete(Unit) }
                    override fun onFailure(reason: Int) { released.complete(Unit) }
                })
                released.await()
            }
        } finally {
            channel.close()
        }
    } catch (e: RuntimeException) {
        // Wi-Fi or its permission may no longer be available at startup.
        currentCoroutineContext().ensureActive()
    }
}

/** A non-persistent, session-specific group. Never evict somebody else's group. */
@Suppress("DEPRECATION") // Wi-Fi Direct reports negotiation failure through NetworkInfo.
@SuppressLint("MissingPermission") // Same Wi-Fi runtime permissions as Quick Share.
internal suspend fun <T> Context.withDirectGroup(
    name: String, password: String, host: Boolean, frequency: Int = 0,
    fallback: Boolean = false, scanAll: Boolean = false, joinTimeoutMs: Long = 1800,
    retryBand: Boolean = true, opportunistic: Boolean = false,
    sixGHz: Boolean = false,
    block: suspend (DirectGroup) -> T
): T {
    val manager = getSystemService(WifiP2pManager::class.java) ?: throw IOException("No P2P service")
    val channel = manager.initialize(applicationContext, Looper.getMainLooper(), null)
        ?: throw IOException("No P2P channel")
    suspend fun group(): WifiP2pGroup? {
        val result = CompletableDeferred<WifiP2pGroup?>()
        manager.requestGroupInfo(channel) { result.complete(it) }
        return result.await()
    }
    // Wi-Fi Direct can be invisible to ConnectivityManager callbacks. Query
    // the P2P service instead of mistaking an existing AP or VPN for this link.
    suspend fun networkState(): NetworkInfo.DetailedState? {
        val result = CompletableDeferred<NetworkInfo.DetailedState?>()
        manager.requestNetworkInfo(channel) { result.complete(it?.detailedState) }
        return result.await()
    }
    suspend fun connectionInfo(): WifiP2pInfo {
        val result = CompletableDeferred<WifiP2pInfo>()
        manager.requestConnectionInfo(channel) { result.complete(it) }
        return result.await()
    }
    suspend fun action(call: (WifiP2pManager.ActionListener) -> Unit) {
        val result = CompletableDeferred<Unit>()
        call(object : WifiP2pManager.ActionListener {
            override fun onSuccess() { result.complete(Unit) }
            override fun onFailure(reason: Int) {
                linkTrace { "p2p action failed reason=$reason" }
                result.completeExceptionally(IOException("P2P error $reason"))
            }
        })
        result.await()
    }
    var requested = false
    var formed = false
    try {
        require(!scanAll || !host && !fallback)
        linkTrace { "group start host=$host frequency=$frequency fallback=$fallback scanAll=$scanAll" }
        // Avoid spending the entire setup budget waiting for a 5 GHz
        // group that Android already removed. Allow DHCP time once formed.
        val link = withTimeout(if (host) 3800 else joinTimeoutMs + 2000) {
            // Some devices keep returning the abandoned group after a failed join.
            // Never remove it or replace a live group belonging to another app.
            val stale = group()?.let {
                if (networkState() != NetworkInfo.DetailedState.FAILED || connectionInfo().groupFormed)
                    throw IOException("P2P busy")
                linkTrace { "ignoring failed P2P negotiation" }
                it.networkName
            }
            var requestedFrequency = frequency
            fun config() = WifiP2pConfig.Builder().setNetworkName(name).setPassphrase(password)
                .enablePersistentMode(false).apply {
                    if (sixGHz && Build.VERSION.SDK_INT >= 36) {
                        setPccModeConnectionType(WifiP2pConfig.PCC_MODE_CONNECTION_TYPE_R2_ONLY)
                    }
                    when {
                        scanAll -> Unit // Use the negotiated SSID and passphrase on any supported channel.
                        requestedFrequency != 0 -> setGroupOperatingFrequency(requestedFrequency)
                        sixGHz -> setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_6GHZ)
                        fallback -> setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
                        else -> setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                    }
                }.build()
            // Wait for the action result before releasing the channel, even if
            // cancellation arrives between the binder request and its callback.
            val requestedAt = android.os.SystemClock.elapsedRealtime()
            val limit = when {
                !host -> joinTimeoutMs
                // For a channel absent from the GO list, allow only a quick
                // same-channel start. Slow starts can involve a firmware retune.
                opportunistic -> 1000L
                else -> 2400L
            }
            fun hostExpired() = android.os.SystemClock.elapsedRealtime() - requestedAt >= limit
            withContext(NonCancellable) {
                withTimeout(1500) {
                    if (host) {
                        try {
                            action { manager.createGroup(channel, config(), it) }
                        } catch (e: IOException) {
                            if (!retryBand || requestedFrequency == 0 || group() != null) throw e
                            // Some chipsets reject a fixed channel while accepting
                            // the same band. Let Android select another 5 GHz channel.
                            // Never start another group that cannot be offered within
                            // the remaining setup budget, including the retry delay.
                            if (hostExpired()) throw e
                            delay(150)
                            if (hostExpired() || group() != null) throw e
                            linkTrace { "group retry automatic 5GHz" }
                            requestedFrequency = 0
                            action { manager.createGroup(channel, config(), it) }
                        }
                    } else action { manager.connect(channel, config(), it) }
                    requested = true
                }
            }
            val started = if (host) requestedAt else android.os.SystemClock.elapsedRealtime()
            var ready: DirectGroup? = null
            var connectedAddress: Inet4Address? = null
            var joining = false
            while (ready == null) {
                delay(100)
                val current = group()?.takeUnless { it.networkName == stale && stale != name }
                // A late GO can report the requested 5 GHz channel even after
                // firmware has moved it to 2.4 GHz. Enforce the formation budget
                // across createGroup and polling, before sending any credentials.
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                val overdue = !fallback && elapsed >= limit
                if (host && !formed && overdue) throw IOException("P2P group creation timed out")
                if (current == null) {
                    // A failed negotiation can leave requestGroupInfo() null for
                    // the entire timeout. Ignore stale FAILED from an older group.
                    if (!host && !fallback && !formed) {
                        when (networkState()) {
                            NetworkInfo.DetailedState.CONNECTING -> joining = true
                            NetworkInfo.DetailedState.FAILED -> if (joining) {
                                linkTrace { "client formation failed" }
                                requested = false // already terminated by Android
                                throw IOException("P2P negotiation failed")
                            }
                            else -> Unit
                        }
                    }
                    // On a negotiated 5 GHz channel Android can still be
                    // connecting when the initial discovery window expires.
                    // Keep the outer formation deadline and fail fast on FAILED.
                    val negotiating = !host && !retryBand && joining && elapsed < limit + 1200
                    if (formed || (overdue && !negotiating)) {
                        linkTrace { "group unavailable host=$host formed=$formed" }
                        throw IOException("P2P group unavailable")
                    }
                    continue
                }
                if (current.networkName != name || current.isGroupOwner != host) throw IOException("Unexpected group")
                if (current.frequency == 0) continue
                val bandMatches = when {
                    sixGHz -> DirectChannels.isSixGHz(current.frequency)
                    scanAll -> current.frequency in 2412..2484 || current.frequency in 5000..5895
                    fallback -> current.frequency in 2412..2484
                    else -> current.frequency in 5000..5895
                }
                if (!bandMatches || !scanAll && requestedFrequency != 0 && current.frequency != requestedFrequency) {
                    throw IOException("Unexpected P2P frequency ${current.frequency}")
                }
                if (!formed) linkTrace { "group formed frequency=${current.frequency}, waiting for IP" }
                formed = true
                val owner = connectionInfo().groupOwnerAddress as? Inet4Address ?: continue
                val iface = NetworkInterface.getByName(current.getInterface()) ?: continue
                val local = iface.inetAddresses.toList().filterIsInstance<Inet4Address>().firstOrNull() ?: continue
                if ((owner == local) != host) continue
                if (!host) {
                    // Android can destroy early TCP sockets when installing the route.
                    // Require CONNECTED and the same group/address on the next poll.
                    if (networkState() != NetworkInfo.DetailedState.CONNECTED) {
                        connectedAddress = null
                        continue
                    }
                    if (connectedAddress != local) {
                        connectedAddress = local
                        continue
                    }
                    linkTrace { "client network connected" }
                }
                ready = DirectGroup(owner, local, current.frequency)
            }
            ready
        }
        linkTrace { "IP ready" }
        return block(link)
    } finally {
        try {
            if (requested) withContext(NonCancellable) {
                withTimeoutOrNull(1500) {
                    if (!formed && !connectionInfo().groupFormed) runCatching { action { manager.cancelConnect(channel, it) } }
                    repeat(6) {
                        delay(120)
                        if (group()?.networkName != name) return@withTimeoutOrNull
                        try {
                            action { manager.removeGroup(channel, it) }
                            return@withTimeoutOrNull
                        } catch (_: IOException) {
                            // Firmware can report BUSY until IP configuration finishes.
                        }
                    }
                }
            }
        } finally {
            channel.close()
        }
    }
}
