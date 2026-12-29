package jp.linkserver.yajudrop.transfer.quickshare

import jp.linkserver.yajudrop.data.utf8Prefix
import jp.linkserver.yajudrop.transfer.displayName
import java.security.SecureRandom
import kotlin.math.abs

/** Quick Share's public, non-contact endpoint info. Hidden advertisements are never listed. */
internal object Endpoint {
    const val SERVICE = "NearbySharing"
    private const val HEADER = 17 // flags, 2-byte salt, 14-byte metadata key
    private val random = SecureRandom()

    fun encode(alias: String): ByteArray {
        val name = alias.displayName().utf8Prefix(96).encodeToByteArray()
        val result = ByteArray(HEADER + 1 + name.size)
        random.nextBytes(result)
        result[0] = 0x22 // version 1, public name, phone
        result[HEADER] = name.size.toByte()
        name.copyInto(result, HEADER + 1)
        return result
    }

    fun name(bytes: ByteArray): String? {
        if (bytes.size <= HEADER) return null
        val flags = bytes.first().toInt() and 0xff
        if (flags ushr 5 > 1 || flags and 0x10 != 0) return null
        val length = bytes[HEADER].toInt() and 0xff
        val start = HEADER + 1
        if (length == 0 || start + length > bytes.size) return null
        return try {
            bytes.decodeToString(start, start + length, throwOnInvalidSequence = true)
                .takeUnless { it.isBlank() }?.displayName()
        } catch (_: java.nio.charset.CharacterCodingException) {
            null
        }
    }

    /** Google Nearby's ShareSession uses signed bytes of the raw UKEY2 authentication token. */
    fun pin(token: ByteArray): String {
        require(token.isNotEmpty())
        var result = 0
        var power = 1
        for (b in token) {
            result = (result + b * power) % 9973
            power = power * 31 % 9973
        }
        return abs(result).toString().padStart(4, '0')
    }
}
