package jp.linkserver.yajudrop.transfer.lan

import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.container.stage
import kotlinx.coroutines.*
import okhttp3.tls.HeldCertificate
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import java.io.*
import java.net.InetAddress
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import org.json.JSONObject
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
    private val withdrawn = CompletableDeferred<Incoming>()
    private val server = LocalServer(receiver, "Receive", InetAddress.getByName("127.0.0.1"),
        0, {}, { offer.complete(it) }, { throw it }, { withdrawn.complete(it) }).apply { start() }
    private val events = object : TransferEvents {
        override fun bytes(done: Long, total: Long, highBandwidth: Boolean?) { assertTrue(done in 0..total) }
        override fun preset(id: String) {}
        override suspend fun confirm(alias: String, digits: String) = true
    }

    @After fun close() = server.close()

    @Test fun iconOrderMatchesLocalSendIncludingSupplementaryGlyphs() {
        val code = verificationCode("F".repeat(64), "0".repeat(64))
        val expected = listOf(0xf04d9, 0xf0597, 0xe2d3, 0xe0df, 0xe5f9, 0xf04be, 0xe089, 0xe6bd,
            0xe090, 0xe4dc, 0xe559, 0xe5b7, 0xe21a, 0xe0df, 0xf04be, 0xe4a2)
        assertEquals(expected, verificationIcons(code).map { it.codePointAt(0) })
    }

    @Test fun verificationUsesBothCertificatesInLocalSendOrder() {
        val a = "a1".repeat(32)
        val b = "0B".repeat(32)
        assertEquals(b + a.uppercase(), verificationCode(a, b))
        assertEquals(verificationCode(b, a), verificationCode(a, b))
    }

    @Test fun showsBundleBeforeApprovalWithoutEncodingOrStartingAnUpload() = runBlocking {
        withTimeout(10000) {
            val target = client.register("127.0.0.1", server.me.port)
            assertTrue(target.canPreviewNames)
            val names = List(29) { "書類 $it 📂.bin" }
            val payload = Outgoing(temp.newFile(), "YajuDrop-01234567.png", encodedSize = 512,
                originalNames = names) { fail("Encoded before acceptance") }
            launch {
                val incoming = offer.await()
                assertEquals(listOf(payload.name), incoming.names)
                assertEquals(names, incoming.originalNames)
                incoming.reject()
            }
            try {
                client.send(target, payload, events)
                fail("rejection expected")
            } catch (_: Rejected) {}
        }
    }

    @Test fun olderLanOfferOmitsPreviewEvenWhenSendingABundle() = runBlocking {
        withTimeout(10000) {
            val peer = server.me.copy(canPreviewNames = false)
            val payload = Outgoing(temp.newFile().apply { writeText("png") }, "YajuDrop-12345678.png",
                originalNames = listOf("private.txt"))
            val send = async { client.send(peer, payload, events) }
            val incoming = offer.await()
            assertTrue(incoming.originalNames.isEmpty())
            incoming.receive(temp.newFolder(), events)
            send.await()
        }
    }

    @Test fun sampleUsesPinnedTlsAndCreatesNoOffer() = runBlocking {
        LocalServer(receiver, "Sample", InetAddress.getByName("127.0.0.1"), 0, {},
            { offer.complete(it) }, { throw it }, discoveryId = "a".repeat(22)).use { target ->
            target.start()
            val peer = client.register("127.0.0.1", target.me.port)
            assertTrue(peer.canCompare)
            assertTrue(client.sample(peer).nanos > 0L)
            assertNull(client.sample(peer, true).refine)
            try {
                client.sample(peer.copy(discoveryId = "b".repeat(22)))
                fail("Stale session accepted")
            } catch (_: PeerChanged) {}
            try {
                client.sample(peer.copy(fingerprint = sender.fingerprint))
                fail("Wrong certificate accepted")
            } catch (_: SSLException) {}
            assertFalse(offer.isCompleted)
        }
    }

    @Test fun optionalBurstRequiresNegotiationAndNeverOffersAFile() = runBlocking {
        LocalServer(receiver, "Sample", InetAddress.getByName("127.0.0.1"), 0, {},
            { offer.complete(it) }, { throw it }, discoveryId = "a".repeat(22), directAvailable = { true }).use { target ->
            target.start()
            val peer = client.register("127.0.0.1", target.me.port)
            assertNull(client.sample(peer).refine)
            val messages = mutableListOf<String>()
            val measurement = client.sample(peer, true) { messages.add(it) }
            try {
                assertTrue(checkNotNull(measurement.refine)() > 0)
                assertEquals(2, messages.size)
                assertTrue(messages.last().contains("bytes=196608"))
            } finally {
                measurement.release()
            }
            assertFalse(offer.isCompleted)
        }
    }

    @Test fun onlyExternalTargetsBypassWhenEnabled() {
        val lan = server.me.copy(yajuModel = false)
        assertFalse(lan.sendOriginals(false))
        assertTrue(lan.sendOriginals(true))
        assertTrue(lan.copy(route = Route.QUICK_SHARE).sendOriginals(true))
        assertFalse(server.me.sendOriginals(true))
        assertFalse(lan.copy(route = Route.NEARBY, direct = true).sendOriginals(true))
    }

    // Opt in to a real socket stall longer than both previous receive limits.
    @Test fun uploadContinuesAfterLongPause() = runBlocking {
        Assume.assumeTrue(System.getenv("YAJUDROP_TEST_STALL") == "1")
        withTimeout(140_000) {
            val file = temp.newFile().apply { writeBytes(Random.nextBytes(2 * 1024 * 1024)) }
            var paused = false
            val senderEvents = object : TransferEvents by events {
                override fun bytes(done: Long, total: Long, highBandwidth: Boolean?) {
                    if (!paused && done >= 512 * 1024 && done < total) {
                        paused = true
                        Thread.sleep(95_000)
                    }
                }
            }
            val send = async { client.send(server.me, Outgoing(file, "pause.png"), senderEvents) }
            val part = offer.await().receive(temp.newFolder(), events).single()
            send.await()
            assertTrue(paused)
            assertArrayEquals(file.readBytes(), part.file.readBytes())
        }
    }

    @Test fun plainBatchRetainsNamesTypesAndContent() = runBlocking {
        withTimeout(15000) {
            val parts = listOf(
                "plain".byteInputStream().stage(temp.newFile(), "通常.txt", "text/plain"),
                byteArrayOf(0, -1).inputStream().stage(temp.newFile(), "data.bin", "application/octet-stream")
            )
            val payload = Outgoing(parts.first().file, "通常.txt", encodedSize = 7, originals = parts)
            val send = async { client.send(server.me, payload, events) }
            val got = offer.await().receive(temp.newFolder(), events)
            send.await()
            assertEquals(2, got.size)
            for (part in parts) {
                val item = got.single { it.entry.name == part.entry.name }
                assertEquals(part.entry.mime, item.entry.mime)
                assertArrayEquals(part.file.readBytes(), item.file.readBytes())
            }
        }
    }

    @Test fun messagePreviewSurvivesTls() = runBlocking {
        withTimeout(15000) {
            val part = "あいう".byteInputStream().stage(temp.newFile(), "message.txt", "text/plain")
            val payload = Outgoing(part.file, part.entry.name, originals = listOf(part), message = true)
            val send = async { client.send(server.me, payload, events) }
            val got = offer.await().receive(temp.newFolder(), events).single()
            send.await()
            assertEquals(CLIP_MIME, got.entry.mime)
            assertArrayEquals(part.file.readBytes(), got.file.readBytes())
        }
    }

    @Test fun registrationAndUploadOverTls() = runBlocking {
        withTimeout(20000) {
            val peer = client.register("127.0.0.1", server.me.port)
            assertEquals(server.me, peer)
            val file = temp.newFile()
            var preparations = 0
            val payload = Outgoing(file, "テスト.png", encodedSize = 3L * 1024 * 1024) {
                assertTrue(offer.isCompleted)
                preparations++
                file.writeBytes(Random.nextBytes(3 * 1024 * 1024))
            }
            try {
                client.send(peer.copy(fingerprint = sender.fingerprint), payload, events)
                fail("Wrong certificate accepted")
            } catch (_: SSLException) {}
            assertEquals(0, preparations)
            val send = async { client.send(peer, payload, events) }
            val request = offer.await()
            assertEquals(0, preparations)
            assertEquals(sender.fingerprint, request.peer.fingerprint)
            val incoming = request.receive(temp.newFolder(), object : TransferEvents by events {
                override fun preset(id: String) = fail("A plain file has no preset")
            }).single()
            send.await()
            assertEquals(1, preparations)
            val part = incoming
            assertEquals("テスト.png", part.entry.name)
            val bytes = file.readBytes()
            assertArrayEquals(bytes, part.file.readBytes())
            assertArrayEquals(java.security.MessageDigest.getInstance("SHA-256").digest(bytes), part.entry.sha256)
            assertEquals(java.util.zip.CRC32().apply { update(bytes) }.value, part.entry.crc)
        }
    }

    @Test fun stoppingAnnouncementsPreservesTheCurrentUpload() = runBlocking {
        withTimeout(15000) {
            val file = temp.newFile().apply { writeText("active") }
            val send = async { client.send(server.me, Outgoing(file, "transfer.png"), events) }
            val request = offer.await()
            server.stopAdvertising()
            val registration = runCatching { client.register("127.0.0.1", server.me.port) }
            assertTrue(registration.exceptionOrNull() is Busy)
            val incoming = request.receive(temp.newFolder(), events).single()
            send.await()
            assertEquals("active", incoming.file.readText())
        }
    }

    @Test fun rejectAndWrongCertificate() {
        assertThrows(SSLException::class.java) { runBlocking { client.register("127.0.0.1", server.me.port, sender.fingerprint) } }
        assertThrows(Rejected::class.java) {
            runBlocking {
                withTimeout(10000) {
                    launch { offer.await().reject() }
                    client.send(server.me, Outgoing(temp.newFile(), "b.png") { fail("Encoded after rejection") }, events)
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
        assertThrows(HttpError::class.java) { jsonObject("[".repeat(1024) + "]".repeat(1024)) }
        assertThrows(HttpError::class.java) { jsonObject("""{"id":{"id":"id","fileName":"../x","size":0}}""").remoteFiles() }
        assertThrows(HttpError::class.java) { jsonObject("""{"id":{"id":"id","fileName":"x","size":-1}}""").remoteFiles() }
    }

    @Test fun manualDestinationsUseUnambiguousLocalAddresses() {
        assertEquals("192.168.0.9", localAddress("192.168.0.9").hostAddress)
        for (input in listOf("192.168.0.256", "192.168.0.010", "example.org", "8.8.8.8", "0.0.0.0")) {
            assertThrows(IllegalArgumentException::class.java) { localAddress(input) }
        }
    }

    @Test fun senderLeavingBeforeApprovalWithdrawsTheOffer() = runBlocking {
        withTimeout(15_000) {
            val sending = async { client.send(server.me, Outgoing(temp.newFile(), "test.png"), events) }
            val pending = offer.await() as Upload
            assertFalse(pending.approval.isCompleted)
            sending.cancelAndJoin()
            val decision = withTimeoutOrNull(4_000) { pending.approval.await() }
            assertEquals("Stale offer after the sender cancelled", false, decision)
            assertSame(pending, withdrawn.await())
        }
    }

    @Test fun receiverCancelClosesSession() = runBlocking {
        withTimeout(15000) {
            val send = async {
                runCatching {
                    val file = temp.newFile().apply { writeBytes(Random.nextBytes(2000000)) }
                    client.send(server.me, Outgoing(file, "test.png"), events)
                }
            }
            val request = offer.await()
            val cancel = object : TransferEvents by events {
                override fun bytes(done: Long, total: Long, highBandwidth: Boolean?) {
                    if (done > 0) request.reject()
                }
            }
            val result = runCatching { request.receive(temp.newFolder(), cancel) }
            assertTrue(result.exceptionOrNull() is Rejected)
            assertTrue(send.await().isFailure)
        }
    }

    @Test fun pinChallengeIsAnsweredOnlyAfterUserInput() = runBlocking {
        val fixture = receiver.context(PeerTrust()).serverSocketFactory
            .createServerSocket(0, 3, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        fixture.use { socket ->
            socket.soTimeout = 12000
            val peer = server.me.copy(port = socket.localPort)
            val input = Outgoing(temp.newFile().apply { writeText("payload") }, "p.png")
            val handler = async(Dispatchers.IO) {
                repeat(3) { attempt ->
                    (socket.accept() as SSLSocket).use { connection ->
                        connection.soTimeout = 5000
                        val request = HttpRequest(connection.inputStream, connection.outputStream)
                        when (attempt) {
                            0 -> {
                                assertEquals("prepare-upload", request.path)
                                assertFalse("pin" in request.query)
                                request.json()
                                connection.outputStream.reply(401)
                            }
                            1 -> {
                                assertEquals("0421", request.query["pin"])
                                assertEquals(input.name, request.json().getJSONObject("files")
                                    .getJSONObject(input.id).getString("fileName"))
                                connection.outputStream.reply(200, JSONObject().put("sessionId", "session")
                                    .put("files", JSONObject().put(input.id, "token")))
                            }
                            else -> {
                                assertEquals("upload", request.path)
                                assertFalse("pin" in request.query)
                                assertEquals("payload", request.body.reader().readText())
                                connection.outputStream.reply(200)
                            }
                        }
                    }
                }
            }
            client.send(peer, input, object : TransferEvents by events {
                override suspend fun pin(alias: String, incorrect: Boolean): String {
                    assertEquals(peer.alias, alias)
                    assertFalse(incorrect)
                    return "0421"
                }
            })
            handler.await()
        }
    }
}
