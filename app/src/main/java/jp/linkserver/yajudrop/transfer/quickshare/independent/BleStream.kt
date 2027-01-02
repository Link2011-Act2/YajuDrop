package jp.linkserver.yajudrop.transfer.quickshare.independent

import java.io.*
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Nearby BLE v2 packets use Weave fragments on GATT and length-prefixed frames on L2CAP. */
internal class BleStream(
    private val client: Boolean,
    private val submit: (ByteArray) -> Boolean,
    private val connected: (Wire) -> Unit,
    private val disconnect: () -> Unit,
    private val framed: Boolean = false,
) : AutoCloseable {
    constructor(packets: Wire, connected: (Wire) -> Unit) :
        this(false, { packets.write(it); true }, connected, packets::close, framed = true)

    var mtu = 23
    private var limit = 20
    private var ready = false
    private var introduced = false
    private var next = 0
    private var expected = 0
    private var partial: ByteArrayOutputStream? = null
    private val incoming = ArrayBlockingQueue<ByteArray>(64)
    private val outgoing = ArrayDeque<Pair<ByteArray, CompletableFuture<Unit>?>>()
    @Volatile private var closed = false
    private val source = object : InputStream() {
        private var data = ByteArrayInputStream(byteArrayOf())
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (data.available() == 0) {
                val payload = incoming.take()
                if (payload.isEmpty()) return -1
                data = ByteArrayInputStream(payload)
            }
            return data.read(bytes, offset, length)
        }
        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) == 1) b[0].toInt() and 255 else -1
        }
    }
    private val sink = object : ByteArrayOutputStream() {
        override fun flush() {
            val bytes = toByteArray()
            reset()
            if (bytes.isEmpty()) return
            val done = CompletableFuture<Unit>()
            message(Advertisement.hash + bytes, done)
            done.get(20, TimeUnit.SECONDS)
        }
    }
    private val wire = Wire(source, sink, Wire.BLE, ::finishSocket, ::close)

    // SAFE_TO_CLOSE_PRIOR_CHANNEL ends the Nearby connection on this medium.
    // End the logical BLE socket too, before releasing the shared GATT link.
    // Only the switching I/O coroutine waits here, never a Bluetooth callback.
    private fun finishSocket() {
        val sent = CompletableFuture<Unit>()
        message(control(2, proto { writeByteArray(1, Advertisement.hash) }), sent)
        sent.get(500, TimeUnit.MILLISECONDS)
    }

    @Synchronized fun request() {
        limit = (mtu - 3).coerceIn(20, 509)
        enqueue(ByteBuffer.allocate(7).put(0x80.toByte()).putShort(1).putShort(1).putShort(limit.toShort()).array())
        next = 1
    }

    @Synchronized fun receive(packet: ByteArray) {
        if (closed) return
        try {
            val input = ByteBuffer.wrap(packet)
            val flags = input.get().toInt() and 255
            require(flags shr 4 and 7 == expected)
            expected = (expected + 1) % 8
            if (!ready) {
                if (client) {
                    require(flags == 0x81 && input.short.toInt() == 1)
                    limit = input.short.toInt().also { require(it in 20..limit) }
                    ready = true
                    message(control(1, proto {
                        writeByteArray(1, Advertisement.hash)
                        writeEnum(2, 2)
                    }))
                    introduced = true
                    connected(wire)
                } else {
                    require(flags == 0x80 && input.short <= 1 && input.short >= 1)
                    val max = input.short.toInt() and 65535
                    limit = minOf((mtu - 3).coerceIn(20, 509), if (max == 0) 509 else max)
                    require(limit >= 20)
                    enqueue(ByteBuffer.allocate(5).put(0x81.toByte()).putShort(1).putShort(limit.toShort()).array())
                    next = 1
                    ready = true
                }
                if (input.hasRemaining()) unpack(ByteArray(input.remaining()).also(input::get))
                return
            }
            require(flags and 128 == 0 && packet.size <= limit)
            if (flags and 8 != 0) {
                require(partial == null)
                partial = ByteArrayOutputStream()
            }
            val buffer = checkNotNull(partial)
            require(buffer.size() + packet.size <= 1024 * 1024)
            buffer.write(packet, 1, packet.size - 1)
            if (flags and 4 != 0) {
                partial = null
                unpack(buffer.toByteArray())
            }
        } catch (_: Exception) {
            close()
        }
    }

    private fun control(type: Int, bytes: ByteArray) = ByteArray(3) + proto {
        writeEnum(1, type)
        writeByteArray(type + 1, bytes)
    }

    internal fun unpack(bytes: ByteArray) {
        require(bytes.size > 3)
        val prefix = bytes.copyOf(3)
        val payload = bytes.copyOfRange(3, bytes.size)
        if (prefix.contentEquals(ByteArray(3))) {
            val control = Fields(payload)
            when (control.int(1)) {
                1 -> {
                    val intro = control.message(2)
                    require(!introduced && intro.int(2) == 2 && intro.bytes(1).contentEquals(Advertisement.hash))
                    introduced = true
                    connected(wire)
                }
                2 -> close()
                3 -> Unit
            }
        } else {
            require(introduced && prefix.contentEquals(Advertisement.hash))
            require(incoming.offer(payload))
            message(control(3, proto {
                writeByteArray(1, Advertisement.hash)
                writeInt32(2, payload.size)
            }))
        }
    }

    private fun message(bytes: ByteArray, done: CompletableFuture<Unit>? = null) {
        if (framed) {
            // Serialize ACKs with application writes, but allow close to interrupt blocked I/O.
            synchronized(submit) {
                if (closed || !submit(bytes)) throw EOFException()
            }
            done?.complete(Unit)
        } else fragment(bytes, done)
    }

    @Synchronized private fun fragment(bytes: ByteArray, done: CompletableFuture<Unit>?) {
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(bytes.size, offset + limit - 1)
            val flags = (next shl 4) or (if (offset == 0) 8 else 0) or (if (end == bytes.size) 4 else 0)
            next = (next + 1) % 8
            enqueue(byteArrayOf(flags.toByte()) + bytes.copyOfRange(offset, end), if (end == bytes.size) done else null)
            offset = end
        }
    }

    private fun enqueue(bytes: ByteArray, done: CompletableFuture<Unit>? = null) {
        check(!closed && outgoing.size < 4096)
        outgoing.addLast(bytes to done)
        if (outgoing.size == 1 && !submit(bytes)) close()
    }

    @Synchronized fun sent(ok: Boolean) {
        if (closed || outgoing.isEmpty()) return
        if (!ok) return close()
        outgoing.removeFirst().second?.complete(Unit)
        if (outgoing.isNotEmpty() && !runCatching { submit(outgoing.first().first) }.getOrDefault(false)) close()
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        outgoing.forEach { it.second?.completeExceptionally(EOFException()) }
        outgoing.clear()
        if (!incoming.offer(byteArrayOf())) {
            incoming.clear()
            incoming.offer(byteArrayOf())
        }
        runCatching(disconnect)
    }
}
