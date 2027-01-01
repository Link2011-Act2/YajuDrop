package jp.linkserver.yajudrop.transfer.quickshare

import jp.linkserver.yajudrop.transfer.Peer
import jp.linkserver.yajudrop.transfer.Route

internal fun quickPeer(alias: String, endpoint: String, target: String) =
    Peer(Route.QUICK_SHARE, alias, endpoint, quickTarget = target, discoveryId = LinkRoles.discoveryId(target))

/**
 * Optional role negotiation between two public endpoints. These are routing hints,
 * never credentials. Both users still check the PIN of the actual connection.
 */
internal object LinkRoles {
    // Private TLV after the public device name. Unknown TLVs are skipped by Share.
    private val prefix = byteArrayOf(0xf1.toByte(), 4, 89, 68, 1)
    // Older private-service advertisements appended this tag. Strip it for discovery deduplication
    // with the public endpoint and LocalSend, never for PIN verification.
    private val bulk = byteArrayOf(0xf2.toByte(), 3, 89, 68, 1)
    fun supportsBulk(info: ByteArray): Boolean {
        val end = info.size - bulk.size
        return end > 18 && bulk.indices.all { info[end + it] == bulk[it] } &&
            role(info.copyOf(end)) == HOST
    }

    private const val HOST = 1
    private const val CLIENT = 2
    private const val CALLBACK = 3
    private const val ID_SIZE = 6

    fun advertise(base: ByteArray, legacy: Boolean): ByteArray =
        base + prefix + (if (legacy) CLIENT else HOST).toByte()

    private fun role(info: ByteArray): Int {
        val start = info.size - prefix.size - 1
        if (start <= 18 || start != 18 + (info[17].toInt() and 255)) return 0
        if (!prefix.indices.all { info[start + it] == prefix[it] }) return 0
        return info.last().toInt()
    }

    // Pin the selected public advertisement, including its random salt. This is
    // a routing check only. Authentication still requires the session PIN.
    fun target(info: ByteArray): String {
        val base = if (supportsBulk(info)) info.copyOf(info.size - bulk.size) else info
        return when (role(base)) {
            HOST, CLIENT -> java.util.Base64.getEncoder().encodeToString(base)
            else -> ""
        }
    }

    // A short-lived join key for discovery only. Keep the full endpoint off the LAN.
    fun discoveryId(target: String): String {
        if (target.isEmpty()) return ""
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(target.encodeToByteArray())
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(hash.copyOf(16))
    }

    fun accepts(selected: String, actual: ByteArray): Boolean =
        !isCallback(actual) && target(actual) == selected

    fun isClient(info: ByteArray) = role(info) == CLIENT
    fun isCallback(info: ByteArray) = role(info) == CALLBACK
    fun callback(info: ByteArray) = info.copyOf().apply { this[lastIndex] = CALLBACK.toByte() }

    // The first six random bytes change with each advertisement session.
    fun id(info: ByteArray) = info.copyOfRange(1, 1 + ID_SIZE)

    fun invite(local: ByteArray, peer: ByteArray, size: Long, wifiConnected: Boolean): ByteArray? {
        if (size < 8L * 1024 * 1024 || wifiConnected || role(local) != HOST || !isClient(peer)) return null
        return id(peer) + id(local)
    }

    fun sender(local: ByteArray, hint: ByteArray): ByteArray? {
        if (!isClient(local) || hint.size != ID_SIZE * 2 || !hint.copyOf(ID_SIZE).contentEquals(id(local))) return null
        return hint.copyOfRange(ID_SIZE, hint.size)
    }

    fun matches(info: ByteArray, sender: ByteArray) = role(info) == HOST && id(info).contentEquals(sender)
}
