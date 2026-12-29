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
    @Volatile var receiver: Peer? = null

    fun respond(command: ByteArray?): ByteArray {
        val peer = receiver
        if (peer == null || command == null ||
            (!select.contentEquals(command) && !(select + 0.toByte()).contentEquals(command)))
            return byteArrayOf(0x6a, 0x82.toByte())
        return ByteBuffer.allocate(41).put(1).put(localAddress(peer.address).address)
            .putShort(peer.port.toShort())
            .put(peer.fingerprint.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
            .putShort(0x9000.toShort()).array()
    }

    fun parse(bytes: ByteArray): Peer {
        require(bytes.size == 41)
        val data = ByteBuffer.wrap(bytes)
        require(data.get().toInt() == 1)
        val address = InetAddress.getByAddress(ByteArray(4).also { data.get(it) }).hostAddress!!
        require(!localAddress(address).isLoopbackAddress)
        val port = data.short.toInt() and 65535
        val fp = ByteArray(32).also { data.get(it) }.hex()
        require(port > 0 && data.short == 0x9000.toShort())
        return Peer(Route.LAN, "YajuDrop", address, port, fp)
    }

    fun read(tag: IsoDep): Peer = tag.use {
        it.connect()
        it.timeout = 3000
        parse(it.transceive(select + 0.toByte()))
    }
}

class TapService : HostApduService() {
    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?) = Tap.respond(commandApdu)
    override fun onDeactivated(reason: Int) = Unit
}
