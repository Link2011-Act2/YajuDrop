package jp.linkserver.yajudrop.container

import jp.linkserver.yajudrop.session.Action
import jp.linkserver.yajudrop.session.resolveInputs
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.*
import java.nio.ByteBuffer
import java.util.zip.*
import javax.imageio.ImageIO
import kotlin.random.Random

class OpenINMUTest {
    @get:Rule val temp = TemporaryFolder()
    private val magic = "INMU114514".toByteArray(Charsets.US_ASCII)
    private val base by lazy {
        val rgb = BufferedImage(11, 7, BufferedImage.TYPE_INT_RGB)
        rgb.setRGB(5, 2, 0xabcdef)
        ByteArrayOutputStream().also { ImageIO.write(rgb, "png", it) }.toByteArray()
    }

    private fun file(name: String, data: ByteArray = byteArrayOf(), mime: String = "application/octet-stream") =
        data.inputStream().stage(temp.newFile(), name, mime)
    private fun encode(vararg files: Part) = ByteArrayOutputStream().also {
        OpenINMU.encode(base.inputStream(), "future-01", files.toList(), it)
    }.toByteArray()
    private fun decode(data: ByteArray) =
        OpenINMU.decode(data.inputStream(), File(temp.newFolder(), "out"))
    private fun rejects(data: ByteArray) {
        val dir = File(temp.newFolder(), "out")
        assertThrows(IOException::class.java) { OpenINMU.decode(data.inputStream(), dir) }
        assertFalse(dir.exists())
    }

    @Test fun ordinaryReceiptsPassThroughAndMixedOffersExpandInOrder() {
        val plain = file("normal.png", base, "image/png")
        val empty = file("empty.txt")
        val wrapped = file("unknown.bin", encode(file("one"), file("two")))
        val direct = resolveInputs(listOf(plain, empty), Action.RECEIVE, {}, {}) { _, _, _ ->
            error("An ordinary receipt must not enter the PNG pipeline")
        }
        assertSame(plain, direct[0])
        assertSame(empty, direct[1])
        val mixed = resolveInputs(listOf(plain, wrapped, empty), Action.RECEIVE, {}, {}) { index, png, remaining ->
            assertEquals(1, index)
            assertEquals(MAX_FILES - 1, remaining)
            png.file.inputStream().use { OpenINMU.decode(it, File(temp.newFolder(), "out")) }
        }
        assertEquals(listOf("normal.png", "one", "two", "empty.txt"), mixed.map { it.entry.name })
        assertArrayEquals(base, mixed[0].file.readBytes())
    }

    @Test fun damagedContainerAndManualExtractionNeverFallBackToPlainFiles() {
        val data = encode(file("one"))
        val truncated = file("broken", data.copyOf(data.size - 1))
        for ((part, action) in listOf(truncated to Action.RECEIVE, file("plain.png", base) to Action.EXTRACT)) {
            assertThrows(IOException::class.java) {
                resolveInputs(listOf(part), action, {}, { fail("Unexpected pass-through") }) { _, png, _ ->
                    png.file.inputStream().use { OpenINMU.decode(it, File(temp.newFolder(), "out")) }
                }
            }
        }
    }

    @Test fun offeredLengthMatchesActualContainer() {
        fun check(vararg parts: Part) {
            val expected = OpenINMU.encodedSize(base.size.toLong(), "future-01", parts.toList())
            assertEquals(expected, encode(*parts).size.toLong())
        }
        val empty = file("空")
        check(empty)
        check(file("boundary", ByteArray(SLICE)))
        check(file("split", ByteArray(SLICE + 1)))
        check(empty, file("資料.pdf", ByteArray(SLICE)), file("x"))
        check(*Array(12) { file("item-$it") })
    }

    @Test fun originalPngAndEarlyIdentity() {
        val data = encode(file("a", Random.nextBytes(2 * SLICE)))
        assertTrue(OpenINMU.marked(data))
        assertEquals("inMu", String(data, 37, 4, Charsets.US_ASCII))
        assertArrayEquals(magic, data.copyOfRange(46, 56))
        assertArrayEquals(byteArrayOf(1, 0, 0, 1, 0, 9), data.copyOfRange(56, 62))
        val prefix = data.inputStream()
        assertEquals(Header("future-01", 1), OpenINMU.peek(prefix))
        assertEquals(75, data.size - prefix.available())
        assertEquals("a", OpenINMU.peekEntries(data.inputStream()).single().name)
        val preview = ByteArrayOutputStream()
        OpenINMU.display(data.inputStream(), preview)
        assertArrayEquals(base, preview.toByteArray())
        assertEquals(0xabcdef, ImageIO.read(data.inputStream()).getRGB(5, 2) and 0xffffff)
    }

    @Test fun aDifferentPrivateChunkDoesNotIdentifyAContainerEvenWithMatchingMagic() {
        val data = encode(file("a"))
        val size = ByteBuffer.wrap(data).getInt(33)
        val first = ByteArrayOutputStream().also {
            DataOutputStream(it).chunk("xxXx", data.copyOfRange(41, 41 + size))
        }
        first.toByteArray().copyInto(data, 33)
        assertFalse(OpenINMU.marked(data))
        assertThrows(InvalidContainer::class.java) { OpenINMU.peek(data.inputStream()) }
        rejects(data)
    }

    @Test fun probingAStreamNeverConsumesThePrefix() {
        val wrapped = encode(file("data", Random.nextBytes(400)))
        for (size in 0..42) {
            val bytes = wrapped.copyOf(size)
            val input = bytes.inputStream().buffered(5)
            assertEquals(size >= 41, OpenINMU.marked(input))
            assertEquals(size >= 41, OpenINMU.marked(input))
            assertArrayEquals(bytes, input.readBytes())
        }
        val ordinary = base.inputStream().buffered(5)
        assertFalse(OpenINMU.marked(ordinary))
        assertArrayEquals(base, ordinary.readBytes())
        val source = wrapped.inputStream().buffered(5)
        assertTrue(OpenINMU.marked(source))
        assertEquals(Header("future-01", 1), OpenINMU.peek(source))
    }

    @Test fun longestPresetFitsTheEarlyHeaderAndRoundTrips() {
        val preset = "p".repeat(64)
        val data = ByteArrayOutputStream().also {
            OpenINMU.encode(base.inputStream(), preset, listOf(file("a"), file("b")), it)
        }.toByteArray()
        assertArrayEquals(magic, data.copyOfRange(46, 56))
        assertArrayEquals(byteArrayOf(1, 1, 0, 2, 0, 64), data.copyOfRange(56, 62))
        val prefix = data.inputStream()
        assertEquals(Header(preset, 2), OpenINMU.peek(prefix))
        assertEquals(130, data.size - prefix.available())
        assertThrows(IOException::class.java) { OpenINMU.peek(data.copyOf(129).inputStream()) }
        assertEquals(listOf("a", "b"), OpenINMU.peekEntries(data.inputStream()).map { it.name })
        assertEquals(Header(preset, 2), OpenINMU.display(data.inputStream(), ByteArrayOutputStream()))
        assertEquals(listOf("a", "b"), decode(data).map { it.entry.name })
        assertThrows(InvalidContainer::class.java) { Header(preset + "p", 2) }
    }

    @Test fun everyMagicByteIsCheckedEvenWithValidChunkCrc() {
        val data = encode(file("a"))
        for (offset in magic.indices) {
            val changed = mutate(data, 0) { it[5 + offset]++ }
            assertTrue(OpenINMU.marked(changed))
            assertThrows(InvalidContainer::class.java) { OpenINMU.peek(changed.inputStream()) }
            assertThrows(InvalidContainer::class.java) { OpenINMU.peekEntries(changed.inputStream()) }
            assertThrows(InvalidContainer::class.java) {
                OpenINMU.display(changed.inputStream(), ByteArrayOutputStream())
            }
            rejects(changed)
        }
    }

    @Test fun markerNeedsFullSignatureAndColorChunksAreChecked() {
        val data = encode(file("document", byteArrayOf(1)))
        assertFalse(OpenINMU.marked(data.clone().apply { this[1] = 0 }))
        val offset = data.asList().windowed(4).indexOf("IDAT".toByteArray().toList()) - 4
        fun insert(vararg values: ByteArray): ByteArray {
            val chunks = ByteArrayOutputStream().also { out ->
                values.forEach { DataOutputStream(out).chunk("sRGB", it) }
            }
            return data.copyOf(offset) + chunks.toByteArray() + data.copyOfRange(offset, data.size)
        }
        assertEquals(1L, decode(insert(byteArrayOf(1))).single().entry.size)
        rejects(insert(byteArrayOf(4)))
        rejects(insert(byteArrayOf(0, 0)))
        rejects(insert(byteArrayOf(1), byteArrayOf(1)))
    }

    @Test fun restoresMultipleIncludingEmptyAndDuplicateNames() {
        val items = listOf(file("空.zip"), file("空.zip", Random.nextBytes(3141)),
            file("あ".repeat(700) + ".apk", Random.nextBytes(1592), "application/vnd.android.package-archive"),
            file("🥟 #1.pdf", "%PDF-".toByteArray(), "application/pdf"), file("image.png", base, "image/png"))
        val decoded = decode(encode(*items.toTypedArray()))
        assertEquals(items.size, decoded.size)
        items.zip(decoded).forEach { (a,b) ->
            assertEquals(a.entry.name, b.entry.name)
            assertEquals(a.entry.mime, b.entry.mime)
            assertArrayEquals(a.file.readBytes(), b.file.readBytes())
            assertArrayEquals(a.entry.sha256, b.entry.sha256)
        }
    }

    @Test fun emptySingleAndBoundarySizes() {
        for (n in listOf(0, 1, SLICE - 1, SLICE, SLICE + 1, 2 * SLICE + 7)) {
            val original = Random(n).nextBytes(n)
            assertArrayEquals(original, decode(encode(file("raw", original))).single().file.readBytes())
        }
    }

    @Test fun originalZipIsOpaque() {
        val bytes = maliciousZip("../untouched")
        assertArrayEquals(bytes, decode(encode(file("本人.zip", bytes))).single().file.readBytes())
    }

    @Test fun largeStreamingRoundTrip() {
        val input = object : InputStream() {
            var left = 128L * SLICE + 3
            override fun read(): Int = error("No byte-at-a-time reads")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (left == 0L) return -1
                val n = minOf(left, len.toLong()).toInt()
                b.fill(left.toByte(), off, off + n)
                left -= n
                return n
            }
        }
        val original = input.stage(temp.newFile(), "large", "application/octet-stream")
        val png = temp.newFile()
        png.outputStream().use { OpenINMU.encode(base.inputStream(), "mur", listOf(original), it) }
        val result = png.inputStream().use { OpenINMU.decode(it, File(temp.root, "result")) }.single()
        result.file.inputStream().use { restored ->
            original.file.inputStream().use { source ->
                val a = ByteArray(BLOCK)
                val b = ByteArray(BLOCK)
                while (true) {
                    val n = source.read(a)
                    assertEquals(n, restored.read(b))
                    if (n < 0) break
                    assertArrayEquals(a, b)
                }
            }
        }
    }

    @Test fun corruptOrStrippedPngNeverPublished() {
        val data = encode(file("a", Random.nextBytes(111)))
        for (n in listOf(0, 1, 8, 33, 40, 70, data.size - 1, data.size - 12)) rejects(data.copyOf(n))
        for (i in data.indices) rejects(data.clone().also { it[i] = (it[i].toInt() xor 1).toByte() })
        rejects(base)
        rejects(data + byteArrayOf(0))
        rejects(data.clone().also { ByteBuffer.wrap(it).putInt(33, Int.MAX_VALUE) })
    }

    private fun mutate(data: ByteArray, kind: Int, change: (ByteArray) -> Unit): ByteArray {
        val buf = ByteBuffer.wrap(data)
        var i = 8
        while (i < data.size) {
            val size = buf.getInt(i)
            if (String(data, i + 4, 4, Charsets.US_ASCII) == "inMu" && data[i + 8].toInt() == kind) {
                val body = data.copyOfRange(i + 8, i + 8 + size)
                change(body)
                val chunk = ByteArrayOutputStream().also { DataOutputStream(it).chunk(PRIVATE, body) }
                return data.copyOf(i) + chunk.toByteArray() + data.copyOfRange(i + size + 12, data.size)
            }
            i += size + 12
        }
        error("Missing record")
    }

    @Test fun validCrcCannotHideBadSequenceVersionOrDigest() {
        val data = encode(file("a", byteArrayOf(42)))
        rejects(mutate(data, 0) { it[5 + magic.size] = 2 })
        rejects(mutate(data, 0) { it[5 + magic.size + 1] = 1 })
        rejects(mutate(data, 2) { it[4] = 1 })
        rejects(mutate(data, 2) { it[5] = 1 })
        rejects(mutate(data, 3) { it[13]++ })
        rejects(mutate(data, 1) { it[7] = '/'.code.toByte() })
        val end = 45 + ByteBuffer.wrap(data).getInt(33)
        rejects(data.copyOf(end) + data.copyOfRange(33, data.size))
    }

    private fun maliciousZip(path: String) = ByteArrayOutputStream().also {
        ZipOutputStream(it).use { zip ->
            zip.putNextEntry(ZipEntry(path))
            zip.write(ByteArray(256 * 1024))
        }
    }.toByteArray()

    @Test fun zipSlipAndCompressedMembersRejected() {
        for (path in listOf("../escape", "/absolute", "0")) {
            val zip = temp.newFile().apply { writeBytes(maliciousZip(path)) }
            assertThrows(IOException::class.java) {
                Archive.extract(zip, listOf(file("test").entry), temp.newFolder()) { _, _ -> }
            }
        }
        listOf("..", "/x", "..\\evil", "a/b", "a\u0000", "x".repeat(4097)).forEach {
            assertThrows(InvalidContainer::class.java) { file(it) }
        }
        assertThrows(InvalidContainer::class.java) { Header("mur", MAX_FILES + 1) }
    }

    @Test fun implausibleDirectoryAndExtraRecordsRejected() {
        val parts = listOf(file("a"), file("b"))
        val archive = temp.newFile()
        val bytes = ByteArrayOutputStream().also { Archive.write(parts, it) { _, _ -> } }.toByteArray()
        val tooBig = bytes.clone().also {
            ByteBuffer.wrap(it).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(it.size - 10, Int.MAX_VALUE)
        }
        for (damaged in listOf(tooBig, bytes + byteArrayOf(0))) {
            archive.writeBytes(damaged)
            assertThrows(InvalidContainer::class.java) {
                Archive.extract(archive, parts.map { it.entry }, temp.newFolder()) { _, _ -> }
            }
        }
    }
}
