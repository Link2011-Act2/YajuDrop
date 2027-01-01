package jp.linkserver.yajudrop.container

import java.io.*
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

internal const val PRIVATE = "inMu"
private const val IMAGE_LIMIT = 8 * SLICE
private val signature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

internal fun hasPngSignature(bytes: ByteArray) =
    bytes.size >= signature.size && signature.indices.all { bytes[it] == signature[it] }

internal fun DataOutputStream.chunk(type: String, body: ByteArray, len: Int = body.size) {
    val name = type.toByteArray(Charsets.US_ASCII)
    val crc = CRC32()
    crc.update(name)
    crc.update(body, 0, len)
    writeInt(len)
    write(name)
    write(body, 0, len)
    writeInt(crc.value.toInt())
}

internal class PngReader(source: InputStream) {
    private val input = DataInputStream(source)
    private var length = 0
    private var type = ""
    private var imageBudget = IMAGE_LIMIT
    private var imageChunks = 0
    private val ihdr: ByteArray
    private var kind = -1

    init {
        valid(ByteArray(8).also(input::readFully).contentEquals(signature))
        valid(next() == "IHDR" && length == 13)
        ihdr = read(13)
        val h = ByteBuffer.wrap(ihdr)
        valid(h.int in 1..2048 && h.int in 1..2048 && h.get().toInt() == 8 &&
            h.get().toInt() in listOf(2, 6) && h.get().toInt() == 0 &&
            h.get().toInt() == 0 && h.get().toInt() == 0)
        next()
    }

    private fun next(): String {
        length = input.readInt()
        valid(length >= 0)
        type = String(ByteArray(4).also(input::readFully), Charsets.US_ASCII)
        valid(type.all { it in 'a'..'z' || it in 'A'..'Z' } && type[2] in 'A'..'Z')
        kind = if (type == PRIVATE && length >= 5) input.readUnsignedByte() else -1
        return type
    }

    private fun read(max: Int): ByteArray {
        valid(length <= max)
        val bytes = ByteArray(length)
        if (kind >= 0) {
            bytes[0] = kind.toByte()
            input.readFully(bytes, 1, length - 1)
        } else input.readFully(bytes)
        val crc = CRC32()
        crc.update(type.toByteArray())
        crc.update(bytes)
        valid(input.readInt() == crc.value.toInt())
        return bytes
    }

    fun record(kind: Int, max: Int, seq: Int): ByteArray {
        valid(type == PRIVATE && length in 5..max + 5)
        val data = read(max + 5)
        valid(data[0].toInt() == kind && ByteBuffer.wrap(data, 1, 4).int == seq)
        return data.copyOfRange(5, data.size)
    }

    fun advance() { next() }

    fun isData() = kind == 2

    /** Reuse one short buffer across all file chunks, including multi-gigabyte inputs. */
    fun data(seq: Int, remaining: Long, buffer: ByteArray, consume: (Int) -> Unit) {
        valid(type == PRIVATE && kind == 2 && length in 6..SLICE + 5 && length - 5 <= remaining)
        val crc = CRC32()
        crc.update(PRIVATE.toByteArray())
        crc.update(kind)
        input.readFully(buffer, 0, 4)
        valid(ByteBuffer.wrap(buffer, 0, 4).int == seq)
        crc.update(buffer, 0, 4)
        var left = length - 5
        while (left != 0) {
            val n = minOf(left, buffer.size)
            input.readFully(buffer, 0, n)
            crc.update(buffer, 0, n)
            consume(n)
            left -= n
        }
        valid(input.readInt() == crc.value.toInt())
    }

    fun begin(out: DataOutputStream) {
        out.write(signature)
        out.chunk("IHDR", ihdr)
    }

    /** Copy only the display plane. Check scanline sizes and filters without allocating a bitmap. */
    fun image(out: DataOutputStream?) {
        val h = ByteBuffer.wrap(ihdr)
        val stride = 1 + h.int * if (ihdr[9].toInt() == 2) 3 else 4
        val expected = stride * h.int
        val inflater = Inflater()
        var decoded = 0
        val buf = ByteArray(BLOCK)
        var seen = false
        val ancillary = mutableSetOf<String>()
        try {
            while (type != PRIVATE && type != "IEND") {
                valid(++imageChunks <= 4096)
                if (type != "IDAT") {
                    valid(!seen && ancillary.add(type))
                    valid(length == when (type) {
                        "sRGB" -> 1
                        "gAMA" -> 4
                        "cHRM" -> 32
                        "sBIT" -> if (ihdr[9].toInt() == 2) 3 else 4
                        "pHYs" -> 9
                        else -> throw InvalidContainer()
                    })
                }
                val data = read(imageBudget)
                imageBudget -= data.size
                if (type == "IDAT") {
                    seen = true
                    inflater.setInput(data)
                    while (!inflater.needsInput()) {
                        val n = inflater.inflate(buf)
                        valid(n > 0 || inflater.finished() || inflater.needsInput())
                        valid(decoded + n <= expected)
                        var p = (stride - decoded % stride) % stride
                        while (p < n) {
                            valid(buf[p].toInt() in 0..4)
                            p += stride
                        }
                        decoded += n
                        if (inflater.finished()) {
                            valid(inflater.remaining == 0)
                            break
                        }
                    }
                } else when (type) {
                    "sRGB" -> valid(data[0].toInt() in 0..3)
                    "gAMA" -> valid(ByteBuffer.wrap(data).int > 0)
                    "cHRM" -> valid((0..7).all { ByteBuffer.wrap(data).getInt(it * 4) >= 0 })
                    "sBIT" -> valid(data.all { it.toInt() in 1..8 })
                    "pHYs" -> valid(data.last().toInt() in 0..1)
                }
                out?.chunk(type, data)
                next()
            }
            valid(seen && decoded == expected && inflater.finished())
        } catch (_: DataFormatException) {
            throw InvalidContainer()
        } finally {
            inflater.end()
        }
    }

    fun end() {
        valid(type == "IEND")
        read(0)
        valid(input.read() == -1)
    }
}

internal fun DataOutputStream.record(kind: Int, seq: Int, data: ByteArray) {
    chunk(PRIVATE, ByteBuffer.allocate(5 + data.size).put(kind.toByte()).putInt(seq).put(data).array())
}
