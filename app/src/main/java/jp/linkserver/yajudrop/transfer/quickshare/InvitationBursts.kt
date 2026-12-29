package jp.linkserver.yajudrop.transfer.quickshare

import java.security.SecureRandom

/** Public Quick Share Fast Initiation v1 service data, excluding the two-byte FE2C UUID. */
internal object FastInitBeacon {
    private val random = SecureRandom()
    private val prefix = byteArrayOf(0xfc.toByte(), 0x12, 0x8e.toByte())
    val model get() = prefix.copyOf()

    // 3 model bytes, flags and power, 9 reserved UWB bytes, salt + 8-byte
    // ephemeral identifier, 1 feature byte. No name, address or contact credential.
    fun silent(): ByteArray = ByteArray(24).also { data ->
        prefix.copyInto(data)
        data[3] = 0x04 // version=0, type=1 (silent), no UWB or certificate
        ByteArray(9).also(random::nextBytes).copyInto(data, 14)
    }

    fun matches(data: ByteArray) = data.size >= 5 && prefix.indices.all { data[it] == prefix[it] }
}

/** Limit advertisement refresh to the start of a distinct scan burst. */
internal class InvitationBursts {
    private var last = -1L
    private var refreshed = -1L

    fun detect(now: Long): Boolean {
        val isNew = last < 0 || now - last > 12_000
        last = now
        if (!isNew || refreshed >= 0 && now - refreshed < 20_000) return false
        refreshed = now
        return true
    }
}
