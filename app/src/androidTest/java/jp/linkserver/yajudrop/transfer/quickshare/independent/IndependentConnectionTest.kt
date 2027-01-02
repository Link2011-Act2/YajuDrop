package jp.linkserver.yajudrop.transfer.quickshare.independent

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.yajudrop.transfer.TransferEvents
import jp.linkserver.yajudrop.transfer.TransferStopped
import jp.linkserver.yajudrop.transfer.quickshare.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

@RunWith(AndroidJUnit4::class)
class IndependentConnectionTest {
    @Test fun directListenerAcceptsIPv4AndClosesWhenCancelled() = runBlocking(Dispatchers.IO) {
        val local = InetAddress.getByName("127.0.0.1") as Inet4Address
        val offered = CompletableDeferred<Int>()
        val pending = launch {
            withDirectClient(local, { port, _ -> offered.complete(port) }) { fail("Unexpected client") }
        }
        val port = withTimeout(3000) { offered.await() }
        withTimeout(3000) { pending.cancelAndJoin() }
        ServerSocket(port, 1, local).close()

        val endpoint = CompletableDeferred<Int>()
        val peer = async {
            Socket(local, endpoint.await()).use { socket ->
                socket.soTimeout = 3000
                assertEquals(42, socket.getInputStream().read())
                socket.getOutputStream().write(7)
            }
        }
        withDirectClient(local, { next, _ -> endpoint.complete(next) }) { socket ->
            socket.soTimeout = 3000
            val response = async { socket.getInputStream().read() }
            socket.getOutputStream().write(42)
            assertEquals(7, response.await())
        }
        peer.await()
    }

    @Test fun encryptedBatchWithEmptyFile() = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val address = InetAddress.getLoopbackAddress()
        val directory = File.createTempFile("nearby", ".test", context.cacheDir)
        check(directory.delete() && directory.mkdir())
        val bytes = randomBytes(65537)
        val files = listOf(
            ShareFile(11, "bytes.bin", bytes.size.toLong(), "application/octet-stream"),
            ShareFile(-3, "empty.txt", 0, "text/plain")
        )
        val events = object : TransferEvents {
            override fun bytes(done: Long, total: Long, highBandwidth: Boolean?) = Unit
            override fun preset(id: String) = Unit
            override suspend fun confirm(alias: String, digits: String) = false
        }
        try {
            withTimeout(15000) {
                ServerSocket(0, 1, address).use { listener ->
                    val server = async {
                        val receiver = NearbyConnection(context, Wire(listener.accept()), "abcd", Endpoint.encode("Receiver"))
                        receiver.run(false) {
                            val offer = ShareProtocol.readIntroduction { receiver.read() }
                            assertEquals(files, offer.files)
                            val batch = ReceivingFiles(offer, directory, events)
                            receiver.control(ShareProtocol.response(ShareProtocol.ACCEPT))
                            while (!batch.complete) receiver.read(batch)
                            receiver.finish(false)
                            val parts = batch.result()
                            assertArrayEquals(bytes, parts.first().file.readBytes())
                            assertArrayEquals(sha256(bytes), parts.first().entry.sha256)
                            assertArrayEquals(byteArrayOf(), parts.last().file.readBytes())
                        }
                    }
                    val client = NearbyConnection(context, Wire(Socket(address, listener.localPort)), "efgh", Endpoint.encode("Sender"))
                    client.run(true) {
                        client.control(ShareProtocol.introduction(files))
                        assertEquals(ShareFrame.Response(ShareProtocol.ACCEPT), client.read())
                        client.sendFiles {
                            val size = bytes.size.toLong()
                            client.write(packet(11, 2, size, 0, bytes.copyOf(65536), false))
                            client.write(packet(-3, 2, 0, 0, byteArrayOf(), true))
                            client.write(packet(11, 2, size, 65536, byteArrayOf(bytes.last()), false))
                            client.write(packet(11, 2, size, size, byteArrayOf(), true))
                        }
                    }
                    server.await()
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun remoteCancelInterruptsSenderAfterApproval() = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val address = InetAddress.getLoopbackAddress()
        withTimeout(15000) {
            ServerSocket(0, 1, address).use { listener ->
                val preparing = CompletableDeferred<Unit>()
                val server = async {
                    val receiver = NearbyConnection(context, Wire(listener.accept()), "abcd", Endpoint.encode("Receiver"))
                    receiver.run(false) {
                        receiver.control(ShareProtocol.response(ShareProtocol.ACCEPT))
                        preparing.await()
                        receiver.control(ShareProtocol.cancel())
                    }
                }
                val client = NearbyConnection(context, Wire(Socket(address, listener.localPort)), "efgh", Endpoint.encode("Sender"))
                client.run(true) {
                    assertEquals(ShareFrame.Response(ShareProtocol.ACCEPT), client.read())
                    try {
                        client.sendFiles {
                            preparing.complete(Unit)
                            awaitCancellation()
                        }
                        fail("Sender ignored cancellation")
                    } catch (_: TransferStopped) { }
                }
                server.await()
            }
        }
    }

    // Real TCP and platform crypto on a single device. No Bluetooth, DNS or Google client.
    @Test fun withdrawRejectAndReconnect() = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val address = InetAddress.getLoopbackAddress()
        withTimeout(30000) {
            ServerSocket(0, 1, address).use { listener ->
                for (status in listOf(0, ShareProtocol.REJECT, ShareProtocol.ACCEPT)) {
                    val pin = CompletableDeferred<String>()
                    val ready = CompletableDeferred<Unit>()
                    val file = ShareFile(123L, "sample.bin", 3, "application/octet-stream")
                    val server = async {
                        val channel = NearbyConnection(context, Wire(listener.accept()), "abcd", Endpoint.encode("Receiver"))
                        channel.run(false) { name ->
                            assertEquals("Sender", name)
                            assertEquals(pin.await(), channel.pin)
                            assertEquals(ShareFrame.Introduction(listOf(file)), channel.read())
                            ready.complete(Unit)
                            if (status == 0) {
                                try {
                                    channel.awaitDecision(CompletableDeferred<Unit>())
                                    fail("Cancelled offer remained active")
                                } catch (_: TransferStopped) { }
                            } else {
                                channel.control(ShareProtocol.response(status))
                                channel.finish(false)
                            }
                        }
                    }
                    val client = NearbyConnection(context, Wire(Socket(address, listener.localPort)), "efgh", Endpoint.encode("Sender"))
                    client.run(true) {
                        pin.complete(client.pin)
                        client.control(ShareProtocol.introduction(file))
                        ready.await()
                        if (status == 0) client.control(ShareProtocol.cancel())
                        else {
                            assertEquals(ShareFrame.Response(status), client.read())
                            if (status == ShareProtocol.ACCEPT) client.sendFiles { }
                            else client.finish(true)
                        }
                    }
                    server.await()
                }
            }
        }
    }
}
