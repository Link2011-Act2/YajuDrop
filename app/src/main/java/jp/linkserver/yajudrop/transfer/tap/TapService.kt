package jp.linkserver.yajudrop.transfer.tap

import android.nfc.cardemulation.HostApduService
import android.nfc.tech.IsoDep
import android.os.Bundle
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.lan.hex
import jp.linkserver.yajudrop.transfer.lan.localAddress
import java.net.InetAddress
import java.nio.ByteBuffer

object Tap {
    private val select = byteArrayOf(0, 0xa4.toByte(), 4, 0, 10, 0xf0.toByte(), 89, 65, 74, 85, 68, 82, 79, 80, 1)
    private val unavailable = byteArrayOf(0x6a, 0x82.toByte())
    private var receiver: Target? = null

    class Target(val lan: Peer?, val nearbyId: String?, val fingerprint: String) {
        fun nearby(peers: List<Peer>): Peer? = peers.singleOrNull {
            nearbyId != null && it.route == Route.NEARBY && it.direct && it.discoveryId == nearbyId
        }?.copy(fingerprint = fingerprint)
    }

    @Synchronized fun listen(target: Target?) {
        receiver = target
    }

    @Synchronized fun respond(command: ByteArray?): ByteArray {
        val target = receiver ?: return unavailable
        if (command == null || (!select.contentEquals(command) && !(select + 0.toByte()).contentEquals(command)))
            return unavailable
        val lan = target.lan
        val id = target.nearbyId
        if (lan == null && id == null) return unavailable
        val flags = (if (lan != null) 1 else 0) or (if (id != null) 2 else 0)
        val data = ByteBuffer.allocate(36 + (if (lan != null) 6 else 0) + (if (id != null) 16 else 0))
        data.put(2).put(flags.toByte())
        data.put(target.fingerprint.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        if (lan != null) data.put(localAddress(lan.address).address).putShort(lan.port.toShort())
        if (id != null) data.put(java.util.Base64.getUrlDecoder().decode(id))
        return data.putShort(0x9000.toShort()).array()
    }

    fun parse(bytes: ByteArray): Target {
        require(bytes.size >= 2)
        val data = ByteBuffer.wrap(bytes)
        val version = data.get().toInt()
        require(version == 1 || version == 2)
        val flags = if (version == 1) 1 else data.get().toInt()
        require(flags in 1..3)
        val hasLan = flags and 1 != 0
        val hasNearby = flags and 2 != 0
        val length = 36 + (if (hasLan) 6 else 0) + (if (hasNearby) 16 else 0)
        require(bytes.size == if (version == 1) 41 else length)
        fun take(size: Int) = ByteArray(size).also { data.get(it) }
        val fingerprint = if (version == 2) take(32).hex() else null
        val lan = if (hasLan) {
            val address = InetAddress.getByAddress(take(4)).hostAddress!!
            require(!localAddress(address).isLoopbackAddress)
            val port = data.short.toInt() and 65535
            require(port > 0)
            Peer(Route.LAN, "YajuDrop", address, port, fingerprint ?: take(32).hex())
        } else null
        val id = if (hasNearby) java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(take(16)) else null
        require(data.short == 0x9000.toShort())
        return Target(lan, id, fingerprint ?: checkNotNull(lan).fingerprint)
    }

    fun read(tag: IsoDep): Target = tag.use {
        it.connect()
        it.timeout = 3000
        parse(it.transceive(select + 0.toByte()))
    }
}

class TapService : HostApduService() {
    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?) = Tap.respond(commandApdu)
    override fun onDeactivated(reason: Int) = Unit
}
