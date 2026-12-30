package jp.linkserver.yajudrop.container

import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.*

/** Only numbered STORED entries are part of the format. Never use a remote name as a path. */
internal object Archive {
    /** STORED entries have known lengths, ASCII names and no data descriptors.
     * ZIP64 adds fields only for values which overflow their 32-bit slot. */
    fun size(parts: List<Part>): Long {
        if (parts.size == 1) return parts.single().entry.size
        val limit = 0xffffffffL
        var offset = 0L
        var directory = 0L
        parts.forEachIndexed { index, part ->
            val name = index.toString().length
            val lengths = if (part.entry.size >= limit) 16 else 0
            val extra = lengths + if (offset >= limit) 8 else 0
            directory += 46 + name + if (extra == 0) 0 else 4 + extra
            offset += part.entry.size + 30 + name + if (lengths == 0) 0 else 4 + lengths
        }
        return offset + directory + 22 + if (offset >= limit) 76 else 0
    }

    fun write(parts: List<Part>, out: OutputStream, progress: Progress) {
        val total = parts.sumOf { it.entry.size }
        var done = 0L
        fun copy(part: Part, dest: OutputStream) {
            val digest = sha()
            val n = part.file.inputStream().use { input ->
                input.pump(part.entry.size) { bytes, len, _ ->
                    digest.update(bytes, 0, len)
                    dest.write(bytes, 0, len)
                    done += len
                    progress(done, total)
                }
            }
            valid(n == part.entry.size && digest.digest().contentEquals(part.entry.sha256))
        }
        if (parts.size == 1) return copy(parts.single(), out)
        ZipOutputStream(out).use { zip ->
            parts.forEachIndexed { index, part ->
                zip.putNextEntry(ZipEntry(index.toString()).apply {
                    method = ZipEntry.STORED
                    size = part.entry.size
                    compressedSize = size
                    crc = part.entry.crc
                    time = 946684800000L
                })
                copy(part, zip)
                zip.closeEntry()
            }
        }
    }

    private fun checkEntry(entry: ZipEntry?, index: Int, expected: Entry) {
        valid(entry != null && entry.name == index.toString() && entry.size == expected.size &&
            entry.method == ZipEntry.STORED && entry.compressedSize == entry.size && entry.crc == expected.crc)
    }

    fun extract(file: File, entries: List<Entry>, dir: File, progress: Progress): List<Part> {
        val total = entries.sumOf { it.size }
        var done = 0L
        // Validate the local records first. No inflation or arbitrary paths are allowed.
        val parts = ZipInputStream(file.inputStream().buffered(BLOCK)).use { zip ->
            entries.mapIndexed { index, expected ->
                checkEntry(zip.nextEntry, index, expected)
                val part = zip.stage(File(dir, "item-$index"), expected.name, expected.mime, expected.size) {
                    progress(done + it, total)
                }
                valid(part.entry.size == expected.size && part.entry.crc == expected.crc &&
                    part.entry.sha256.contentEquals(expected.sha256))
                done += expected.size
                part
            }.also { valid(zip.nextEntry == null) }
        }
        valid(file.length() - total in 0..(entries.size * 256L + 256))
        checkDirectory(file, entries.size)
        ZipFile(file).use { archive ->
            valid(archive.size() == entries.size)
            val records = archive.entries()
            entries.forEachIndexed { i, entry ->
                valid(records.hasMoreElements())
                checkEntry(records.nextElement(), i, entry)
            }
            valid(!records.hasMoreElements())
        }
        return parts
    }

    /** Do not let a forged EOCD cause ZipFile to index the payload as a giant directory. */
    private fun checkDirectory(file: File, count: Int) = RandomAccessFile(file, "r").use { input ->
        fun read(at: Long, length: Int): ByteBuffer {
            valid(at >= 0 && at <= input.length() - length)
            input.seek(at)
            return ByteBuffer.wrap(ByteArray(length).also(input::readFully)).order(ByteOrder.LITTLE_ENDIAN)
        }
        val end = input.length() - 22
        val trailer = read(end, 22)
        valid(trailer.int == 0x06054b50 && trailer.int == 0)
        valid(trailer.short.toInt() == count && trailer.short.toInt() == count)
        val size = trailer.int.toLong() and 0xffffffffL
        val offset = trailer.int.toLong() and 0xffffffffL
        valid(trailer.short.toInt() == 0 && size in count * 46L..count * 256L)
        if (offset != 0xffffffffL) {
            valid(offset + size == end)
        } else {
            val locator = read(end - 20, 20)
            valid(locator.int == 0x07064b50 && locator.int == 0)
            val position = locator.long
            valid(position == end - 76 && locator.int == 1)
            val zip64 = read(position, 56)
            valid(zip64.int == 0x06064b50 && zip64.long == 44L)
            zip64.int // versions
            valid(zip64.long == 0L && zip64.long == count.toLong() && zip64.long == count.toLong())
            valid(zip64.long == size && zip64.long == position - size)
        }
    }
}
