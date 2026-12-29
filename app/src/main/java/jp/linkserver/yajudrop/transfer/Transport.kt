package jp.linkserver.yajudrop.transfer

import java.io.File
import java.io.IOException
import java.util.UUID

enum class Route(val title: String) { LAN("LocalSend"), NEARBY("Nearby"), QUICK_SHARE("Quick Share") }

private val generatedPng = Regex("YajuDrop-[a-f0-9]{8}\\.png")
fun String.isTransferPngName() = matches(generatedPng)

data class Peer(
    val route: Route,
    val alias: String,
    val address: String,
    val port: Int = 0,
    val fingerprint: String = "",
) {
    val key get() = "$route/$address/$port"
}

data class WireFile(val file: File, val name: String, val mime: String, val containerOnly: Boolean = false)
data class Outgoing(
    val file: File, val preset: String, val name: String, val id: String = UUID.randomUUID().toString(),
)

class Rejected : IOException()
class Busy : IOException()
class PeerChanged : IOException()
class PinRequired : IOException()
class TransferStopped : IOException()
class NoSpace : IOException()

interface TransferEvents {
    fun bytes(done: Long, total: Long)
    fun preset(id: String)
    fun useLocalCover() {}
    fun items(first: String, count: Int) {}
    suspend fun confirm(alias: String, digits: String): Boolean
    suspend fun pin(alias: String, incorrect: Boolean): String = throw PinRequired()
}

interface Incoming {
    val peer: Peer
    val names: List<String>
    val size: Long?
    val digits: String? get() = null
    fun reject()
    suspend fun receive(dir: File, events: TransferEvents): List<WireFile>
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

fun String.displayName(): String = filterNot {
    it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069'
}.trim().take(80).ifEmpty { "名前のない端末" }
