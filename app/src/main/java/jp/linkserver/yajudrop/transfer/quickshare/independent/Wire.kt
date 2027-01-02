package jp.linkserver.yajudrop.transfer.quickshare.independent

import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import jp.linkserver.yajudrop.transfer.quickshare.DirectGroup
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

internal inline fun proto(block: CodedOutputStream.() -> Unit): ByteArray {
    val buffer = ByteArrayOutputStream()
    CodedOutputStream.newInstance(buffer, 256).apply(block).flush()
    return buffer.toByteArray()
}

// Place one large byte field into its final buffer. Small headers and trailers
// are built separately so the payload isn't copied through a growing stream.
internal fun bytesField(field: Int, data: ByteArray, prefix: ByteArray? = null, suffix: ByteArray? = null,
    reuse: ByteArray? = null): ByteArray {
    val size = (prefix?.size ?: 0) + CodedOutputStream.computeByteArraySize(field, data) + (suffix?.size ?: 0)
    val result = reuse?.takeIf { it.size == size } ?: ByteArray(size)
    CodedOutputStream.newInstance(result).apply {
        if (prefix != null) writeRawBytes(prefix)
        writeByteArray(field, data)
        if (suffix != null) writeRawBytes(suffix)
        checkNoSpaceLeft()
    }
    return result
}

// Parse only one level. Nested messages are decoded explicitly by their schema.
// Reject duplicate singular fields, group wire types and excessive field counts.
internal class Fields private constructor(private val source: ByteArray, offset: Int, size: Int) {
    constructor(bytes: ByteArray, size: Int = bytes.size) : this(bytes, 0, size)

    // A nested message is a bounded view of this frame, not a copy of the file chunk.
    private class Region(val start: Int, val size: Int)
    private val fields = mutableMapOf<Int, MutableList<Any>>()

    init {
        require(offset in 0..source.size && size in 0..source.size - offset)
        val input = CodedInputStream.newInstance(source, offset, size)
        var count = 0
        while (!input.isAtEnd) {
            require(++count <= 128)
            val tag = input.readTag()
            val value: Any = when (tag and 7) {
                0 -> input.readInt64()
                2 -> {
                    val length = input.readRawVarint32()
                    val position = input.totalBytesRead
                    require(length in 0..(size - position))
                    input.skipRawBytes(length)
                    Region(offset + position, length)
                }
                1, 5 -> { require(input.skipField(tag)); continue }
                else -> throw IllegalArgumentException("Invalid protobuf wire type")
            }
            fields.getOrPut(tag ushr 3) { mutableListOf() }.add(value)
        }
    }

    fun numbers(field: Int) = fields[field].orEmpty().map { it as Long }
    // Protobuf readers must accept both packed and unpacked repeated int32.
    fun repeatedInts(field: Int): List<Int> = buildList {
        for (value in fields[field].orEmpty()) {
            if (value is Long) {
                require(size < 128)
                add(Math.toIntExact(value))
            } else {
                val region = value as Region
                val input = CodedInputStream.newInstance(source, region.start, region.size)
                while (!input.isAtEnd) {
                    require(size < 128)
                    add(input.readInt32())
                }
            }
        }
    }

    fun messages(field: Int) = fields[field].orEmpty().map { nested(it as Region) }
    private fun nested(view: Region) = Fields(source, view.start, view.size)
    fun <T> withBytes(field: Int, read: (ByteArray, Int, Int) -> T): T {
        val view = requireNotNull(fields[field]).single() as Region
        return read(source, view.start, view.size)
    }
    fun slice(field: Int) = (fields[field]?.single() as Region?)?.let {
        Slice(source, it.start, it.size)
    }
    class Slice(val buffer: ByteArray, val start: Int, val size: Int)
    fun optional(field: Int) = (fields[field]?.single() as Region?)?.let {
        source.copyOfRange(it.start, it.start + it.size)
    }
    fun bytes(field: Int) = requireNotNull(optional(field))
    fun message(field: Int) = nested(requireNotNull(fields[field]).single() as Region)
    fun string(field: Int) = bytes(field).decodeToString(throwOnInvalidSequence = true)
    fun number(field: Int, default: Long? = null) = requireNotNull(fields[field]?.single() as Long? ?: default)
    fun int(field: Int, default: Int? = null) = Math.toIntExact(number(field, default?.toLong()))
}

internal fun frame(type: Int, body: ByteArray) = proto {
    writeEnum(1, 1)
    writeByteArray(2, proto {
        writeEnum(1, type)
        writeByteArray(type + 1, body)
    })
}

internal class Offline(bytes: ByteArray) {
    private val v1 = Fields(bytes).apply { require(int(1) == 1) }.message(2)
    val type = v1.int(1)
    val body by lazy(LazyThreadSafetyMode.NONE) { v1.message(type + 1) }
}

// Nearby Connections uses the same big-endian framing on all stream media.
internal class Wire(
    input: InputStream, output: OutputStream, val medium: Int,
    private val beforeSwitchClose: (() -> Unit)? = null,
    private val release: () -> Unit,
) : AutoCloseable {
    constructor(socket: Socket, group: DirectGroup? = null) :
        this(socket.getInputStream(), socket.getOutputStream(), if (group == null) LAN else DIRECT, release = socket::close) {
        if (group == null) lanPeer = socket.inetAddress as? java.net.Inet4Address
        frequency = group?.frequency ?: 0
        groupOwner = group?.isOwner
        ipv6 = socket.localAddress is java.net.Inet6Address
    }

    var groupOwner: Boolean? = null
        private set
    var frequency: Int = 0
        private set
    var ipv6: Boolean? = null
        private set

    var lanPeer: java.net.Inet4Address? = null
        private set

    private val source = DataInputStream(input.buffered(65536))
    private val sink = DataOutputStream(output.buffered(65536))
    fun read(limit: Int = 1024 * 1024, reuse: ByteArray? = null): ByteArray {
        val size = source.readInt()
        require(size in 1..limit)
        return (reuse?.takeIf { it.size == size } ?: ByteArray(size)).also(source::readFully)
    }

    // The first four bytes are reserved by SecureChannel. One contiguous write
    // also avoids flushing a lone length prefix for large Wi-Fi payloads.
    fun writeFrame(buffer: ByteArray, size: Int) {
        require(size in 1..buffer.size - 4)
        buffer[0] = (size ushr 24).toByte()
        buffer[1] = (size ushr 16).toByte()
        buffer[2] = (size ushr 8).toByte()
        buffer[3] = size.toByte()
        sink.write(buffer, 0, size + 4)
        sink.flush()
    }

    fun write(bytes: ByteArray) {
        sink.writeInt(bytes.size)
        sink.write(bytes)
        sink.flush()
    }

    fun closeAfterSwitch() {
        runCatching { beforeSwitchClose?.invoke() }
        close()
    }

    override fun close() { runCatching(release) }

    companion object {
        const val BLUETOOTH = 2
        const val BLE = 4
        const val LAN = 5
        const val DIRECT = 8
    }
}
