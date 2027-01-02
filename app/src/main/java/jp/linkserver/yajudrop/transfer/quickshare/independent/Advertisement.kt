package jp.linkserver.yajudrop.transfer.quickshare.independent

import jp.linkserver.yajudrop.transfer.quickshare.Endpoint
import jp.linkserver.yajudrop.transfer.quickshare.LinkRoles
import java.nio.ByteBuffer
import java.util.Base64

internal object Advertisement {
    const val SERVICE = "_FC9F5ED42C8A._tcp."
    val hash = sha256(Endpoint.SERVICE.toByteArray()).copyOf(3)
    // google/nearby mediums/ble/bloom_filter.cc, Murmur3 x64_128("NearbySharing", 0).
    // Low 64 bits = 798579c252d5fe64. Five combined signed hashes modulo 80.
    private val positions = intArrayOf(57, 56, 5, 28, 33)
    fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    fun decode(value: String): ByteArray = Base64.getUrlDecoder().decode(value)
    fun name(id: String) = encode(byteArrayOf(0x23) + id.toByteArray() + hash + ByteArray(2))
    fun id(bytes: ByteArray): String {
        require(bytes.size >= 10 && bytes[0] == 0x23.toByte() && bytes.copyOfRange(5, 8).contentEquals(hash))
        return bytes.decodeToString(1, 5, true)
    }

    fun slot(id: String, info: ByteArray): ByteArray {
        val body = byteArrayOf(0x23) + hash + id.toByteArray() + info.size.toByte() + info + ByteArray(7)
        return byteArrayOf(0x48) + hash + ByteBuffer.allocate(4).putInt(body.size).array() + body + randomBytes(2)
    }

    // Bit zero in the extra-fields mask announces a big-endian L2CAP PSM.
    fun withPsm(slot: ByteArray, psm: Int) = slot + byteArrayOf(1, (psm ushr 8).toByte(), psm.toByte())

    // Nearby BleL2capPacket: queries and the data connection use the same PSM.
    fun negotiate(packets: Wire, slot: ByteArray): Boolean {
        while (true) {
            val request = packets.read(6)
            when (request[0].toInt()) {
                1 -> {
                    require(request.size == 6 && request[1].toInt() == 0 && request[2].toInt() == 3)
                    if (request.copyOfRange(3, 6).contentEquals(hash)) {
                        packets.write(byteArrayOf(21, (slot.size ushr 8).toByte(), slot.size.toByte()) + slot)
                    } else packets.write(byteArrayOf(22))
                }
                2 -> {
                    require(request.size == 1)
                    return false
                }
                3 -> {
                    require(request.size == 1)
                    packets.write(byteArrayOf(23))
                    return true
                }
                else -> throw IllegalArgumentException("Unexpected BLE command")
            }
        }
    }

    fun header(slot: ByteArray, psm: Int = 0): ByteArray {
        val bits = ByteArray(10)
        for (i in positions + IntArray(5) { random.nextInt(80) }) {
            bits[i / 8] = (bits[i / 8].toInt() or (1 shl (i % 8))).toByte()
        }
        return byteArrayOf(0x41) + bits + sha256(randomBytes(4) + slot).copyOf(4) +
            byteArrayOf((psm ushr 8).toByte(), psm.toByte())
    }

    fun matches(data: ByteArray) = slots(data) > 0

    fun slots(data: ByteArray): Int {
        val bytes = when (data.size) {
            15, 17 -> data
            20, 23, 24 -> runCatching { decode(data.decodeToString()) }.getOrNull() ?: return 0
            else -> return 0
        }
        if (bytes.size !in 15..17 || bytes[0].toInt() and 0xe0 != 0x40 ||
            positions.any { bytes[1 + it / 8].toInt() and (1 shl (it % 8)) == 0 }) return 0
        return bytes[0].toInt() and 0x0f
    }

    fun publicName(info: ByteArray) = Endpoint.name(info)?.takeUnless { LinkRoles.isCallback(info) }

    class Identity(val id: String, val info: ByteArray, val mac: ByteArray?) {
        fun publicPeer() = publicName(info) != null
    }

    fun classic(name: String): Identity {
        val bytes = decode(name)
        val remote = id(bytes)
        // One flags byte and six reserved bytes follow the service hash.
        require(bytes.size >= 16)
        val length = bytes[15].toInt() and 255
        require(length <= bytes.size - 16)
        return Identity(remote, bytes.copyOfRange(16, 16 + length), null)
    }

    fun parse(slot: ByteArray): Identity {
        val input = ByteBuffer.wrap(slot)
        require(input.get().toInt() and 0xfe == 0x48)
        require(ByteArray(3).also(input::get).contentEquals(hash))
        val length = input.int
        require(length in 15..input.remaining())
        require(input.get() == 0x23.toByte() && ByteArray(3).also(input::get).contentEquals(hash))
        val id = ByteArray(4).also(input::get).decodeToString(throwOnInvalidSequence = true)
        val size = input.get().toInt() and 255
        require(size <= length - 15)
        val info = ByteArray(size).also(input::get)
        val mac = ByteArray(6).also(input::get).takeUnless { it.all { b -> b == 0.toByte() } }
        return Identity(id, info, mac)
    }
}
