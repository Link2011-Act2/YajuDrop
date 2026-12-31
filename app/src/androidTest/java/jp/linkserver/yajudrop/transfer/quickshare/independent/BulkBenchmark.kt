package jp.linkserver.yajudrop.transfer.quickshare.independent

import android.os.Debug
import android.os.Process
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.zip.CRC32

/** Opt in with -e bench true. One warmup, three samples per size. No radio or user files. */
class BulkBenchmark {
    private fun allocated() = Debug.getRuntimeStat("art.gc.bytes-allocated").toLong()
    private fun collections() = Debug.getRuntimeStat("art.gc.gc-count").toLong()
    private fun cpu() = Process.getElapsedCpuTime()
    private fun report(message: String) { Log.i("YajuBench", message) }

    @Test fun loopback() = runBlocking(Dispatchers.IO) {
        if (InstrumentationRegistry.getArguments().getString("bench") != "true") return@runBlocking
        val directory = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("bench", ".bin", directory)
        try {
            val source = randomBytes(512 * 1024)
            val hash = MessageDigest.getInstance("SHA-256")
            val crc = CRC32()
            val write = System.nanoTime()
            file.outputStream().use { out ->
                repeat(256) { out.write(source) }
                out.fd.sync()
            }
            val read = System.nanoTime()
            file.inputStream().use { input -> while (input.read(source) > 0) Unit }
            val digest = System.nanoTime()
            repeat(256) { hash.update(source); crc.update(source) }
            report("128MiB writeSync=${(read-write)/1000000} read=${(digest-read)/1000000} hashCrc=${(System.nanoTime()-digest)/1000000}")
            val expected = hash.digest()
            for (kib in listOf(256, 512)) repeat(4) { round ->
                transfer(file, kib * 1024, round, expected, crc.value)
            }
        } finally {
            file.delete()
        }
    }

    private suspend fun transfer(file: File, size: Int, round: Int, expected: ByteArray, crc: Long) = coroutineScope {
        val address = InetAddress.getLoopbackAddress()
        val total = file.length()
        ServerSocket(0, 1, address).use { server ->
            val ready = CompletableDeferred<Unit>()
            val rx = async(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.soTimeout = 15000
                    val wire = Wire(socket)
                    val secure = handshake(wire, false)
                    val hash = MessageDigest.getInstance("SHA-256")
                    val checksum = CRC32()
                    var bytes: ByteArray? = null
                    var recycled: ByteArray? = null
                    var offset = 0L
                    var open = 0L
                    var parse = 0L
                    var check = 0L
                    ready.complete(Unit)
                    while (offset < total) {
                        val encoded = wire.read(reuse = bytes)
                        bytes = encoded
                        val a = System.nanoTime()
                        val payload = secure.open(encoded, recycled)
                        val b = System.nanoTime()
                        val chunk = Chunk(Offline(payload).body)
                        val c = System.nanoTime()
                        require(chunk.offset == offset && chunk.size == total)
                        hash.update(chunk.bytes.buffer, chunk.bytes.start, chunk.bytes.size)
                        checksum.update(chunk.bytes.buffer, chunk.bytes.start, chunk.bytes.size)
                        recycled = chunk.bytes.buffer
                        offset += chunk.bytes.size
                        open += b - a
                        parse += c - b
                        check += System.nanoTime() - c
                    }
                    assertArrayEquals(expected, hash.digest())
                    assertEquals(crc, checksum.value)
                    "open=${open/1000000} parse=${parse/1000000} hash=${check/1000000}"
                }
            }
            Socket(address, server.localPort).use { socket ->
                socket.soTimeout = 15000
                val wire = Wire(socket)
                val secure = handshake(wire, true)
                ready.await()
                val buffer = ByteArray(size)
                var previous: ByteArray? = null
                var disk = 0L
                var pack = 0L
                var seal = 0L
                var send = 0L
                val alloc = allocated()
                val gc = collections()
                val process = cpu()
                val start = System.nanoTime()
                java.io.DataInputStream(file.inputStream()).use { input ->
                    var offset = 0L
                    while (offset < total) {
                        val a = System.nanoTime()
                        input.readFully(buffer)
                        val b = System.nanoTime()
                        val packet = packet(1, 2, total, offset, buffer, false, "bench.bin", previous)
                        previous = packet
                        val c = System.nanoTime()
                        secure.seal(packet) { encoded, length ->
                            val d = System.nanoTime()
                            wire.writeFrame(encoded, length)
                            seal += d - c
                            send += System.nanoTime() - d
                        }
                        disk += b - a
                        pack += c - b
                        offset += size
                    }
                }
                val result = rx.await()
                val ms = (System.nanoTime() - start) / 1000000
                report("chunk=${size/1024} round=$round ms=$ms allocKiB=${(allocated()-alloc)/1024} gc=${collections()-gc} cpu=${cpu()-process} disk=${disk/1000000} pack=${pack/1000000} seal=${seal/1000000} write=${send/1000000} $result")
            }
        }
    }
}
