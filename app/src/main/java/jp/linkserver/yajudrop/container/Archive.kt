package jp.linkserver.yajudrop.container

import java.io.*
import java.util.zip.*

/** Only numbered STORED entries are part of the format. Never use a remote name as a path. */
internal object Archive {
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
        // Bound the central directory before asking the platform to index it.
        valid(file.length() - total in 0..(entries.size * 256L + 256))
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
}
