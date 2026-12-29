package jp.linkserver.yajudrop.transfer.lan

import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.*
import okhttp3.tls.HeldCertificate
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import java.io.*
import java.net.InetAddress
import javax.net.ssl.SSLException
import kotlin.random.Random

class LocalSendTest {
    @get:Rule val temp = TemporaryFolder()
    private fun identity() = HeldCertificate.Builder().rsa2048().commonName("test").build().run {
        Identity(keyPair.private, certificate)
    }
    private val receiver = identity()
    private val sender = identity()
    private val client = LocalClient(Peer(Route.LAN, "Send", "127.0.0.1", PORT, sender.fingerprint), sender)
    private val offer = CompletableDeferred<Incoming>()
    private val server = LocalServer(receiver, "Receive", InetAddress.getByName("127.0.0.1"),
        0, {}, { offer.complete(it) }, { throw it }).apply { start() }
    private val events = object : TransferEvents {
        override fun bytes(done: Long, total: Long) { assertTrue(done in 0..total) }
        override fun preset(id: String) {}
        override suspend fun confirm(alias: String, digits: String) = true
    }

    @After fun close() = server.close()

    @Test fun registrationAndUploadOverTls() = runBlocking {
        withTimeout(20000) {
            val peer = client.register("127.0.0.1", server.me.port)
            assertEquals(server.me, peer)
            val file = temp.newFile().apply { writeBytes(Random.nextBytes(3 * 1024 * 1024)) }
            val send = async { client.send(peer, Outgoing(file, "mur", "テスト.png"), events) }
            val request = offer.await()
            assertEquals(sender.fingerprint, request.peer.fingerprint)
            val incoming = request.receive(temp.newFolder(), events).single()
            send.await()
            assertEquals("テスト.png", incoming.name)
            assertArrayEquals(file.readBytes(), incoming.file.readBytes())
        }
    }

    @Test fun rejectAndWrongCertificate() {
        assertThrows(SSLException::class.java) { runBlocking { client.register("127.0.0.1", server.me.port, sender.fingerprint) } }
        assertThrows(Rejected::class.java) {
            runBlocking {
                withTimeout(10000) {
                    launch { offer.await().reject() }
                    client.send(server.me, Outgoing(temp.newFile(), "a", "b.png"), events)
                }
            }
        }
    }

    @Test fun chunkedBodyAndFrameAmbiguity() {
        fun request(head: String) = HttpRequest(("POST ${ROOT}upload HTTP/1.1\r\n" + head +
            "\r\n\r\n4\r\nabcd\r\n1\r\ne\r\n0\r\n\r\n").byteInputStream(), ByteArrayOutputStream())
        assertEquals("abcde", request("Transfer-Encoding: chunked").body.reader().readText())
        assertThrows(HttpError::class.java) { request("Content-Length: 1\r\nTransfer-Encoding: chunked") }
        assertThrows(HttpError::class.java) { request("Content-Length: 1\r\nContent-Length: 2") }
    }
}
