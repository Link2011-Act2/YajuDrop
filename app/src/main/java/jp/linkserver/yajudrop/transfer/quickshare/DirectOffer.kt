package jp.linkserver.yajudrop.transfer.quickshare

import java.security.SecureRandom
import java.util.Base64

/** Private, post-PIN control messages. Never put credentials in a public advertisement. */
internal object DirectOffer {
    private const val PREFIX = "YJD-DIRECT-1 "
    const val SKIP = "skip"
    const val JOINED = "joined"
    fun encode(message: String) = (PREFIX + message).encodeToByteArray()
    fun matches(bytes: ByteArray) = bytes.size in PREFIX.length..256 &&
        PREFIX.indices.all { bytes[it].toInt() == PREFIX[it].code }
    fun decode(bytes: ByteArray): String {
        require(matches(bytes))
        return bytes.decodeToString(throwOnInvalidSequence = true).drop(PREFIX.length)
    }

    class Group(val name: String, val password: String, val frequency: Int, val port: Int,
        val fingerprint: String, val ticket: String) {
        init {
            require(name.matches(Regex("DIRECT-[a-f0-9]{16}")))
            require(password.matches(Regex("[A-Za-z0-9_-]{32}")))
            require((frequency in 5000..5895 || frequency in 2412..2484) && port in 1024..65535)
            require(fingerprint.matches(Regex("[A-F0-9]{64}")))
            require(ticket.matches(Regex("[A-Za-z0-9_-]{32}")))
        }
        fun message() = "$name $password $frequency $port $fingerprint $ticket"
    }

    fun parse(message: String): Group {
        val parts = message.split(' ', limit = 7)
        require(parts.size == 6)
        return Group(parts[0], parts[1], parts[2].toInt(), parts[3].toInt(), parts[4], parts[5])
    }

    fun secret(): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(24).also(SecureRandom()::nextBytes))

    // A long group setup can include a channel switch which is not
    // reflected in the initial WifiP2pGroup snapshot.
    fun scanAll(frequency: Int, waitedMs: Long) = frequency in 5000..5895 && waitedMs >= 1000

    fun host(sender: Boolean, local: Boolean, remote: Boolean) =
        if (local != remote) local else !sender
}
