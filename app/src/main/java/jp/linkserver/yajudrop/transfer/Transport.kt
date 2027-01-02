package jp.linkserver.yajudrop.transfer

import jp.linkserver.yajudrop.R
import androidx.annotation.StringRes
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.nearby.connection.BandwidthInfo
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.tasks.Task
import jp.linkserver.yajudrop.container.Part
import jp.linkserver.yajudrop.container.MAX_FILES
import jp.linkserver.yajudrop.container.validEntryName
import jp.linkserver.yajudrop.data.aliasInput
import kotlinx.coroutines.tasks.await
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.UUID

enum class Route(@get:StringRes val titleRes: Int) {
    LAN(R.string.route_lan), NEARBY(R.string.route_nearby), QUICK_SHARE(R.string.route_quick), MTA(R.string.route_mta);

    // A Connections endpoint ID can change when the advertiser restarts.
    val needsRediscovery get() = this != LAN
}

private val generatedPng = Regex("YajuDrop-[a-f0-9]{8}\\.png")
fun String.isTransferPngName() = matches(generatedPng)

data class Peer(
    val route: Route,
    val alias: String,
    val address: String,
    val port: Int = 0,
    val fingerprint: String = "",
    val quickTarget: String = "",
    val direct: Boolean = false,
    val yajuModel: Boolean = false,
    val discoveryId: String = "",
    val lastSeen: Long = 0,
    val canCompare: Boolean = false,
    val canPreviewNames: Boolean = false,
) {
    val yaju get() = yajuModel || direct || quickTarget.isNotEmpty()
    @get:StringRes val labelRes get() = when {
        route == Route.NEARBY -> R.string.peer_nearby
        route == Route.LAN && yaju -> R.string.peer_lan
        else -> route.titleRes
    }
    val key get() = "$route/$address/$port"
}

internal const val CLIP_MIME = "application/vnd.yajudrop.clipboard+utf8"
internal const val CLIP_LIMIT = 1024 * 1024

internal fun Peer.sendOriginals(enabled: Boolean) = enabled && !yaju && route != Route.NEARBY

data class Outgoing(
    val file: File, val name: String, val id: String = UUID.randomUUID().toString(),
    val encodedSize: Long = file.length(),
    val originals: List<Part> = emptyList(),
    val message: Boolean = false,
    val originalNames: List<String> = emptyList(),
    private val prepare: (suspend () -> Unit)? = null,
) {
    suspend fun afterApproval() {
        prepare?.invoke()
        if (originals.isEmpty()) {
            if (!file.isFile || file.length() != encodedSize) throw TransferStopped()
        } else if (originals.any { !it.file.isFile || it.file.length() != it.entry.size }) throw TransferStopped()
    }
}

// Entry names exclude control characters, so LF preserves order and duplicates.
// An oversized preview must never block the actual transfer.
internal const val MAX_NAMES_BYTES = 128 * 1024
internal fun Outgoing.namePreview(limit: Int = MAX_NAMES_BYTES): String {
    if (originals.isNotEmpty() || !name.isTransferPngName()) return ""
    return originalNames.joinToString("\n").takeIf { it.encodeToByteArray().size <= limit }.orEmpty()
}

internal fun parseNames(text: String): List<String> {
    if (text.isEmpty()) return emptyList()
    require(text.encodeToByteArray().size <= MAX_NAMES_BYTES)
    val names = text.split('\n', limit = MAX_FILES + 1)
    require(names.size <= MAX_FILES && names.all { it.validEntryName() })
    return names
}

// Sliding idle limits, never a deadline on the total duration of a transfer.
internal const val TRANSFER_IDLE_MS = 120_000L
internal const val DIRECT_READ_MS = 90_000

// Only the first byte can be delayed by local encoding. Keep normal idle
// timeouts once data starts and bound the allowance for untrusted offers.
internal fun encodingGraceMs(size: Long) = (size / 8192L).coerceIn(0L, 300_000L)

class Rejected : IOException()
class Busy : IOException()
class PeerChanged : IOException()
class PinRequired : IOException()
class TransferStopped : IOException()
internal class LinkUnavailable : IOException()
class NoSpace : IOException()

/** Only the explicit rejection status says anything about the other person's decision. */
internal fun connectionFailure(status: Int): IOException = when (status) {
    ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED -> Rejected()
    CommonStatusCodes.TIMEOUT -> SocketTimeoutException()
    else -> TransferStopped()
}

/** A failed radio setup may finish the request Task before any lifecycle callback. */
internal suspend fun Task<Void>.awaitConnectionRequest() {
    try {
        await()
    } catch (e: ApiException) {
        throw connectionFailure(e.statusCode).apply { initCause(e) }
    }
}

/** A quality hint is never a byte count or a measured speed. */
internal fun highBandwidth(quality: Int): Boolean? = when (quality) {
    BandwidthInfo.Quality.HIGH -> true
    BandwidthInfo.Quality.LOW, BandwidthInfo.Quality.MEDIUM -> false
    else -> null
}

enum class TransferMedium { DIRECT, BLE, BLUETOOTH, LAN }

data class TransferLink(
    val medium: TransferMedium,
    val frequency: Int = 0,
    val ipv6: Boolean? = null,
    val groupOwner: Boolean? = null,
    val widthReport: WidthReport? = null,
)

interface TransferEvents {
    fun link(info: TransferLink) {}
    fun bytes(done: Long, total: Long, highBandwidth: Boolean? = null)
    /** Only after the transport has reported success for every file. */
    fun verifying(done: Long, total: Long) {}
    fun preset(id: String)
    fun verification(code: String) {}
    fun items(first: String, count: Int) {}
    suspend fun confirm(alias: String, digits: String): Boolean
    suspend fun pin(alias: String, incorrect: Boolean): String = throw PinRequired()
}

interface Incoming {
    val peer: Peer
    val names: List<String>
    val originalNames: List<String> get() = emptyList()
    val verification: String? get() = null
    val clipboard: Boolean get() = false
    val size: Long?
    val digits: String? get() = null
    fun reject()
    suspend fun receive(dir: File, events: TransferEvents): List<Part>
}

interface Transport : AutoCloseable {
    /** Stop discovery and announcements without disconnecting a transfer in progress. */
    fun stopAdvertising()
    suspend fun send(peer: Peer, payload: Outgoing, events: TransferEvents)
}

interface RadioTransport : Transport {
    val scanning: Boolean
    suspend fun start()
    suspend fun discover()
    fun stopDiscovery()
}

fun String.displayName(): String = trim().aliasInput(80).trim()
    .takeIf { name -> name.any { !it.isWhitespace() && it.category != CharCategory.FORMAT } }
    ?: ""
