package jp.linkserver.yajudrop.transfer.quickshare

import jp.linkserver.yajudrop.transfer.lan.Identity
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class BleTlsTest {
    private fun identity(): Identity {
        val cert = HeldCertificate.Builder().ecdsa256().build()
        return Identity(cert.keyPair.private, cert.certificate)
    }

    private fun channel(socket: Socket, client: Boolean, sixGHz: Boolean): BleTls {
        socket.soTimeout = 5000
        socket.tcpNoDelay = true
        val fragmented = object : FilterInputStream(socket.getInputStream()) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(103, len))
        }
        return BleTls(identity(), client, fragmented, socket.getOutputStream(), sixGHz)
    }

    @Test fun fragmentedMutualTlsAndLargeWrites() {
        exchange(false, false)
        exchange(true, false)
        exchange(false, true)
        exchange(true, true)
    }

    private fun exchange(senderSix: Boolean, receiverSix: Boolean) {
        val data = ByteArray(65537) { it.toByte() }
        ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { listener ->
            val result = FutureTask {
                listener.accept().use {
                    val receiver = channel(it, false, receiverSix)
                    val pin = receiver.authenticate()
                    assertTrue(receiver.previewNames)
                    assertTrue(receiver.dualStack)
                    assertTrue(receiver.ownerRates)
                    assertEquals(senderSix && receiverSix, receiver.sixGHz)
                    val copy = ByteArray(data.size)
                    receiver.input.readFully(copy)
                    assertArrayEquals(data, copy)
                    receiver.send(byteArrayOf(1))
                    pin
                }
            }
            Thread(result).start()
            Socket(listener.inetAddress, listener.localPort).use {
                val sender = channel(it, true, senderSix)
                val pin = sender.authenticate()
                assertTrue(sender.previewNames)
                assertTrue(sender.dualStack)
                assertTrue(sender.ownerRates)
                assertEquals(senderSix && receiverSix, sender.sixGHz)
                assertTrue(pin.matches(Regex("[0-9]{4}")))
                sender.send(data)
                assertEquals(1, sender.input.read())
                assertEquals(pin, result.get(6, TimeUnit.SECONDS))
            }
        }
    }

    @Test fun rejectsTruncatedHandshake() {
        val channel = BleTls(identity(), false, byteArrayOf(22, 3, 3, 0, 8, 0).inputStream(), ByteArrayOutputStream())
        assertThrows(IOException::class.java) { channel.authenticate() }
    }
}
