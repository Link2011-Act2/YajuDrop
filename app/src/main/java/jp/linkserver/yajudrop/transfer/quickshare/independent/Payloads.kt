package jp.linkserver.yajudrop.transfer.quickshare.independent

import com.google.protobuf.CodedOutputStream
import jp.linkserver.yajudrop.container.Entry
import jp.linkserver.yajudrop.container.OpenINMU
import jp.linkserver.yajudrop.container.Part
import jp.linkserver.yajudrop.container.sha
import jp.linkserver.yajudrop.transfer.TransferEvents
import jp.linkserver.yajudrop.transfer.quickshare.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32

internal class Chunk(body: Fields) {
    val id: Long
    val type: Int
    val size: Long
    val offset: Long
    val bytes: Fields.Slice
    val last: Boolean

    init {
        val header = body.message(2)
        val data = body.message(3)
        id = header.number(1)
        type = header.int(2)
        size = header.number(3)
        offset = data.number(2, 0)
        bytes = data.slice(3) ?: Fields.Slice(byteArrayOf(), 0, 0)
        last = data.int(1, 0) and 1 != 0
        require(type in 1..2 && offset in 0..size && bytes.size <= size - offset)
        require(if (last) offset + bytes.size == size else bytes.size > 0)
    }
}

internal fun packet(id: Long, type: Int, size: Long, offset: Long, data: ByteArray,
    last: Boolean, name: String? = null, reuse: ByteArray? = null): ByteArray {
    val header = proto {
        writeInt64(1, id)
        writeEnum(2, type)
        writeInt64(3, size)
        if (type == 2 && name != null) writeString(5, name)
    }
    // OfflineFrame > V1Frame > PayloadTransferFrame > PayloadChunk.
    // Size the nested fields first to copy the actual chunk just once.
    fun nested(field: Int, length: Int) = CodedOutputStream.computeTagSize(field) +
        CodedOutputStream.computeUInt32SizeNoTag(length) + length
    fun CodedOutputStream.begin(field: Int, length: Int) {
        writeTag(field, com.google.protobuf.WireFormat.WIRETYPE_LENGTH_DELIMITED)
        writeUInt32NoTag(length)
    }
    val flag = if (last) 1 else 0
    val chunk = CodedOutputStream.computeInt32Size(1, flag) + CodedOutputStream.computeInt64Size(2, offset) +
        if (data.isNotEmpty()) nested(3, data.size) else 0
    val payload = CodedOutputStream.computeEnumSize(1, 1) + nested(2, header.size) + nested(3, chunk)
    val v1 = CodedOutputStream.computeEnumSize(1, 3) + nested(4, payload)
    val length = CodedOutputStream.computeEnumSize(1, 1) + nested(2, v1)
    val result = reuse?.takeIf { it.size == length } ?: ByteArray(length)
    CodedOutputStream.newInstance(result).apply {
        writeEnum(1, 1)
        begin(2, v1)
        writeEnum(1, 3)
        begin(4, payload)
        writeEnum(1, 1)
        writeByteArray(2, header)
        begin(3, chunk)
        writeInt32(1, flag)
        writeInt64(2, offset)
        if (data.isNotEmpty()) writeByteArray(3, data)
        checkNoSpaceLeft()
    }
    return result
}

internal class Controls {
    private val partial = mutableMapOf<Long, Pair<Long, ByteArrayOutputStream>>()

    fun accept(chunk: Chunk): ByteArray? {
        require(chunk.type == 1 && chunk.size in 1L..32768L)
        val (size, buffer) = partial.getOrPut(chunk.id) {
            require(partial.size < 8)
            chunk.size to ByteArrayOutputStream()
        }
        require(size == chunk.size && chunk.offset == buffer.size().toLong())
        chunk.bytes.let { buffer.write(it.buffer, it.start, it.size) }
        if (!chunk.last) return null
        partial.remove(chunk.id)
        return buffer.toByteArray()
    }
}

/** Only an accepted Introduction can allocate files. Preserve offer order across interleaved chunks. */
internal class ReceivingFiles(
    private val intro: ShareFrame.Introduction,
    directory: File,
    private val events: TransferEvents,
) : AutoCloseable {
    private class Target(val file: File, val meta: ShareFile) {
        val hash = sha()
        val crc = CRC32()
        var offset = 0L
        var result: Part? = null
    }

    private val files = intro.files.mapIndexed { i, meta -> Target(directory.quickFile(i), meta) }
        .associateBy { it.meta.payloadId }
    // Keep sequential writes open. A peer can interleave hundreds of files,
    // so switch streams on ID changes instead of keeping a descriptor per file.
    private var writing: Target? = null
    private var stream: FileOutputStream? = null
    override fun close() {
        val previous = stream
        stream = null
        writing = null
        previous?.close()
    }

    private val prefix = ByteArrayOutputStream()
    private var transferred = 0L
    private var remaining = files.size
    val complete get() = remaining == 0
    val idleLimitMs get() = intro.idleLimitMs(transferred)
    fun owns(id: Long) = id in files
    fun result() = files.values.map { checkNotNull(it.result) }

    fun accept(chunk: Chunk, fast: Boolean) {
        val target = files.getValue(chunk.id)
        val meta = target.meta
        require(chunk.type == (if (intro.text) 1 else 2) && chunk.size == meta.size)
        require(target.result == null && chunk.offset == target.offset)
        val bytes = chunk.bytes
        if (writing !== target) {
            close()
            stream = FileOutputStream(target.file, target.offset != 0L)
            writing = target
        }
        checkNotNull(stream).write(bytes.buffer, bytes.start, bytes.size)
        if (chunk.last) close()
        target.hash.update(bytes.buffer, bytes.start, bytes.size)
        target.crc.update(bytes.buffer, bytes.start, bytes.size)
        target.offset += bytes.size
        if (chunk.id == intro.files.first().payloadId && prefix.size() < 256) {
            prefix.write(bytes.buffer, bytes.start, minOf(256 - prefix.size(), bytes.size))
            if (prefix.size() == 256 || chunk.last) {
                val sample = prefix.toByteArray()
                if (OpenINMU.marked(sample)) runCatching { OpenINMU.peek(sample.inputStream()).preset }
                    .getOrNull()?.let(events::preset)
            }
        }
        if (chunk.last) {
            target.result = Part(target.file, Entry(meta.name, meta.mime, target.offset, target.hash.digest(), target.crc.value))
            remaining--
        }
        transferred += bytes.size
        events.bytes(transferred, intro.size, fast)
    }
}
