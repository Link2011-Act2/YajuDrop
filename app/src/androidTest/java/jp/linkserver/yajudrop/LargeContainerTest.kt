package jp.linkserver.yajudrop

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.yajudrop.container.*
import jp.linkserver.yajudrop.data.Preset
import jp.linkserver.yajudrop.data.Previews
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.*
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LargeContainerTest {
    /** Cross both ZIP64 boundaries: an individual member and the central directory offset. */
    @Test fun zip64Bundle() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("zip64") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val size = (1L shl 32) + 5
        val dir = File(app.cacheDir, UUID.randomUUID().toString())
        check(app.cacheDir.usableSpace > size * 4)
        check(dir.mkdir())
        try {
            val source = File(dir, "sparse")
            RandomAccessFile(source, "rw").use {
                it.writeByte(42)
                it.seek(size - 1)
                it.writeByte(73)
            }
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            val crc = java.util.zip.CRC32()
            source.inputStream().use {
                it.pump(size) { b, n, _ -> digest.update(b, 0, n); crc.update(b, 0, n) }
            }
            val first = Part(source, Entry("large.bin", "application/octet-stream", size, digest.digest(), crc.value))
            val second = byteArrayOf(13, 10).inputStream().stage(File(dir, "small"), "末尾.txt", "text/plain")
            val png = File(dir, "out.png")
            png.outputStream().buffered(BLOCK).use {
                OpenINMU.encode(Preset.MUR.png(app), Preset.MUR.id, listOf(first, second), it)
            }
            assertTrue(png.length() > size)
            source.delete()
            val files = png.inputStream().buffered(BLOCK).use {
                OpenINMU.decode(it, File(dir, "restored"))
            }
            assertEquals(2, files.size)
            assertEquals(size, files.first().file.length())
            assertArrayEquals(first.entry.sha256, files.first().entry.sha256)
            assertEquals(second.entry.name, files.last().entry.name)
            assertArrayEquals(second.file.readBytes(), files.last().file.readBytes())
            RandomAccessFile(files.first().file, "r").use {
                assertEquals(42, it.read())
                it.seek(size - 1)
                assertEquals(73, it.read())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    /** Explicit opt-in to avoid multi-GB flash writes on every developer test run. */
    @Test fun beyondSignedInt() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("largeFile") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val size = (1L shl 31) + 131071
        val dir = File(app.cacheDir, UUID.randomUUID().toString())
        check(app.cacheDir.usableSpace > size * 3)
        check(dir.mkdir())
        try {
            val source = object : InputStream() {
                var left = size
                override fun read(): Int = error("Use bulk reads")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (left == 0L) return -1
                    val n = minOf(left, len.toLong()).toInt()
                    b.fill((left / BLOCK % 251).toByte(), off, off + n)
                    left -= n
                    return n
                }
            }
            val item = source.stage(File(dir, "in"), "large.bin", "application/octet-stream")
            val out = File(dir, "out.png")
            val preset = Preset.MUR
            out.outputStream().use { OpenINMU.encode(preset.png(app), preset.id, listOf(item), it) }
            assertTrue(out.length() > size)
            assertTrue(Previews(app).actual(out).sameAs(preset.image(app)))
            item.file.delete()
            val part = out.inputStream().buffered(BLOCK).use {
                OpenINMU.decode(it, File(dir, "restored")).single()
            }
            assertEquals(size, part.file.length())
            assertArrayEquals(item.entry.sha256, part.entry.sha256)
            val hash = java.security.MessageDigest.getInstance("SHA-256")
            part.file.inputStream().use { it.pump(size) { b, n, _ -> hash.update(b, 0, n) } }
            assertArrayEquals(item.entry.sha256, hash.digest())
        } finally {
            dir.deleteRecursively()
        }
    }
}
