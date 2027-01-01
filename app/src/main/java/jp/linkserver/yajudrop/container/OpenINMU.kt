package jp.linkserver.yajudrop.container

import java.io.*
import java.nio.ByteBuffer
import java.security.MessageDigest

/** Open Image-Nested Multi-file Unit (OpenINMU), version 1. */
object OpenINMU {
    private const val PREFIX_BYTES = 41 // PNG signature, IHDR, next length and chunk type
    private fun PngReader.headerBytes() = record(0, Manifest.maxHeaderBytes, 0)

    /** Reads exactly the signature, IHDR and first private chunk, even on a live socket. */
    fun peek(source: InputStream): Header = Manifest.header(PngReader(source).headerBytes())

    /** Names are hints until the complete stream has passed validation. */
    fun peekEntries(source: InputStream): List<Entry> {
        val png = PngReader(source)
        val header = Manifest.header(png.headerBytes())
        png.advance()
        return Manifest.entries(png.record(1, MAX_MANIFEST, 0), header.count)
    }

    /** A malformed container carrying our marker must not silently become a regular LocalSend file. */
    fun marked(prefix: ByteArray): Boolean =
        prefix.size >= PREFIX_BYTES && hasPngSignature(prefix) &&
            String(prefix, 37, 4, Charsets.US_ASCII) == PRIVATE

    /** Peek without consuming bytes. A short ordinary file, including an empty file, is valid input. */
    internal fun marked(input: BufferedInputStream): Boolean {
        val prefix = ByteArray(PREFIX_BYTES)
        input.mark(prefix.size)
        return try {
            DataInputStream(input).readFully(prefix)
            marked(prefix)
        } catch (_: EOFException) {
            false
        } finally {
            input.reset()
        }
    }

    /** Exact offer size without reading any payload bytes. Each record adds
     * a 12-byte PNG chunk envelope and a 5-byte kind/sequence prefix. */
    fun encodedSize(baseBytes: Long, preset: String, parts: List<Part>): Long {
        val header = Manifest.header(Header(preset, parts.size))
        val metadata = Manifest.entries(parts)
        val data = Archive.size(parts)
        val slices = (data + SLICE - 1) / SLICE
        return baseBytes + header.size + metadata.size + data + 40 + 17 * (3 + slices)
    }

    fun encode(
        base: InputStream, preset: String, parts: List<Part>, target: OutputStream,
        progress: Progress = { _, _ -> },
    ) {
        val header = Manifest.header(Header(preset, parts.size))
        val metadata = Manifest.entries(parts)
        val digest = sha().apply { update(header); update(metadata) }
        val png = PngReader(base)
        val out = DataOutputStream(target)
        png.begin(out)
        out.record(0, 0, header)
        out.record(1, 0, metadata)
        png.image(out)
        png.end()
        val payload = Slices(out, digest)
        Archive.write(parts, payload, progress)
        payload.finish()
        out.chunk("IEND", byteArrayOf())
        out.flush()
    }

    /** Read IDAT from the actual output; do not pass arbitrary file chunks to a bitmap decoder. */
    fun display(source: InputStream, destination: OutputStream): Header {
        val png = PngReader(source)
        val header = Manifest.header(png.headerBytes())
        png.advance()
        Manifest.entries(png.record(1, MAX_MANIFEST, 0), header.count)
        png.advance()
        val out = DataOutputStream(destination)
        png.begin(out)
        png.image(out)
        out.chunk("IEND", byteArrayOf())
        out.flush()
        return header
    }

    /** The caller creates a new empty directory and publishes results only after success. */
    fun decode(
        source: InputStream, dir: File, progress: Progress = { _, _ -> },
        expanding: Progress = { _, _ -> },
    ): List<Part> {
        require(dir.mkdir())
        try {
            val png = PngReader(source)
            val header = png.headerBytes()
            val info = Manifest.header(header)
            png.advance()
            val metadata = png.record(1, MAX_MANIFEST, 0)
            val entries = Manifest.entries(metadata, info.count)
            val total = entries.sumOf { it.size }
            val max = total + if (info.count > 1) info.count * 256L + 256 else 0L
            val digest = sha().apply { update(header); update(metadata) }
            png.advance()
            png.image(null)
            val raw = File(dir, "payload")
            val contentHash = sha()
            val crc = java.util.zip.CRC32()
            var count = 0L
            var seq = 0
            val buffer = ByteArray(BLOCK)
            raw.outputStream().use { out ->
                while (png.isData()) {
                    valid(count % SLICE == 0L && count < max)
                    png.data(seq++, max - count, buffer) { n ->
                        digest.update(buffer, 0, n)
                        if (info.count == 1) {
                            contentHash.update(buffer, 0, n)
                            crc.update(buffer, 0, n)
                        }
                        out.write(buffer, 0, n)
                        count += n
                        progress(count.coerceAtMost(total), total)
                    }
                    png.advance()
                }
            }
            val footer = ByteBuffer.wrap(png.record(3, 40, seq))
            valid(footer.remaining() == 40 && footer.long == count)
            valid(MessageDigest.isEqual(digest.digest(), ByteArray(32).also { footer.get(it) }))
            png.advance()
            png.end()
            if (info.count == 1) {
                val entry = entries.single()
                valid(count == entry.size && contentHash.digest().contentEquals(entry.sha256) &&
                    crc.value == entry.crc)
                return listOf(Part(raw, entry))
            }
            val result = Archive.extract(raw, entries, dir, expanding)
            raw.delete()
            return result
        } catch (e: Exception) {
            dir.deleteRecursively()
            if (e is EOFException || e is java.util.zip.ZipException ||
                e is java.nio.charset.CharacterCodingException) throw InvalidContainer()
            throw e
        }
    }

    private class Slices(val out: DataOutputStream, val digest: MessageDigest) : OutputStream() {
        private val block = ByteArray(SLICE + 5)
        private var pos = 5
        private var seq = 0
        private var size = 0L

        override fun write(b: Int) {
            block[pos++] = b.toByte()
            if (pos == block.size) emit()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var start = off
            while (start < off + len) {
                val n = minOf(block.size - pos, off + len - start)
                b.copyInto(block, pos, start, start + n)
                start += n
                pos += n
                if (pos == block.size) emit()
            }
        }

        private fun emit() {
            ByteBuffer.wrap(block).put(2).putInt(seq++)
            digest.update(block, 5, pos - 5)
            size += pos - 5
            out.chunk(PRIVATE, block, pos)
            pos = 5
        }

        fun finish() {
            if (pos > 5) emit()
            out.record(3, seq, ByteBuffer.allocate(40).putLong(size).put(digest.digest()).array())
        }
    }
}
