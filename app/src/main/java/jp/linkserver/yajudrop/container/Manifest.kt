package jp.linkserver.yajudrop.container

import java.io.*
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.zip.CRC32

const val MAX_FILES = 256
const val MAX_CONTENT = 1L shl 40
const val BLOCK = 64 * 1024
internal const val SLICE = 1024 * 1024
internal const val MAX_MANIFEST = 2 * SLICE
private const val MAX_PRESET_BYTES = 64
typealias Progress = (Long, Long) -> Unit

class InvalidContainer(message: String = "Invalid OpenINMU") : IOException(message)
internal fun valid(condition: Boolean) {
    if (!condition) throw InvalidContainer()
}

internal fun String.validEntryName() = isNotBlank() && this != "." && this != ".." &&
    none { it == '/' || it == '\\' || it.isISOControl() } && toByteArray().size <= 4096

data class Entry(
    val name: String,
    val mime: String,
    val size: Long,
    val sha256: ByteArray,
    val crc: Long,
) {
    init {
        valid(name.validEntryName())
        valid(mime.isNotBlank() && mime.none(Char::isISOControl) && mime.toByteArray().size <= 512)
        valid(size in 0..MAX_CONTENT && sha256.size == 32 && crc in 0..0xffffffffL)
    }
}

data class Part(val file: File, val entry: Entry)
data class Header(val preset: String, val count: Int) {
    init {
        valid(count in 1..MAX_FILES && preset.matches(Regex("[a-zA-Z0-9_.-]{1,$MAX_PRESET_BYTES}")))
    }
}

internal fun sha() = MessageDigest.getInstance("SHA-256")

/** Stage non-seekable provider streams once. The caller owns the temporary directory. */
fun InputStream.stage(
    target: File, name: String, mime: String, limit: Long = MAX_CONTENT,
    onBytes: (Long) -> Unit = {},
): Part {
    val hash = sha()
    val crc = CRC32()
    val size = target.outputStream().use { out ->
        pump(limit) { bytes, n, total ->
            hash.update(bytes, 0, n)
            crc.update(bytes, 0, n)
            out.write(bytes, 0, n)
            onBytes(total)
        }
    }
    return Part(target, Entry(name, mime, size, hash.digest(), crc.value))
}

inline fun InputStream.pump(limit: Long, consume: (ByteArray, Int, Long) -> Unit): Long {
    val buffer = ByteArray(BLOCK)
    var count = 0L
    while (true) {
        val n = read(buffer)
        if (n < 0) return count
        if (n == 0 || n > limit - count) throw InvalidContainer("Stream exceeds limit")
        count += n
        consume(buffer, n, count)
    }
}

internal object Manifest {
    private val magic = "INMU114514".toByteArray(Charsets.US_ASCII)
    private const val VERSION = 1
    // Magic, version, mode, file count, preset length and preset ID.
    val maxHeaderBytes = magic.size + 1 + 1 + 2 + 2 + MAX_PRESET_BYTES

    private fun DataOutputStream.string(value: String) {
        val bytes = value.toByteArray()
        writeShort(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.string(max: Int): String {
        val size = readUnsignedShort()
        valid(size in 1..max && size <= available())
        return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(ByteArray(size).also(::readFully))).toString()
    }

    private fun bytes(block: DataOutputStream.() -> Unit) =
        ByteArrayOutputStream().also { DataOutputStream(it).block() }.toByteArray()

    fun header(info: Header) = bytes {
        write(magic)
        writeByte(VERSION)
        writeByte(if (info.count == 1) 0 else 1)
        writeShort(info.count)
        string(info.preset)
    }

    fun header(bytes: ByteArray): Header = DataInputStream(bytes.inputStream()).run {
        valid(ByteArray(magic.size).also(::readFully).contentEquals(magic))
        valid(readUnsignedByte() == VERSION)
        val mode = readUnsignedByte()
        val count = readUnsignedShort()
        val result = Header(string(MAX_PRESET_BYTES), count)
        valid(available() == 0 && mode == if (count == 1) 0 else 1)
        result
    }

    fun entries(parts: List<Part>) = bytes {
        valid(parts.sumOf { it.entry.size } <= MAX_CONTENT)
        for ((_, entry) in parts) {
            string(entry.name)
            string(entry.mime)
            writeLong(entry.size)
            write(entry.sha256)
            writeInt(entry.crc.toInt())
        }
    }

    fun entries(bytes: ByteArray, count: Int): List<Entry> = DataInputStream(bytes.inputStream()).run {
        val list = List(count) {
            Entry(string(4096), string(512), readLong(), ByteArray(32).also(::readFully),
                readInt().toLong() and 0xffffffffL)
        }
        valid(list.sumOf { it.size } <= MAX_CONTENT && available() == 0)
        list
    }
}
