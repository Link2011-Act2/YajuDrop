package jp.linkserver.yajudrop

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.yajudrop.container.*
import jp.linkserver.yajudrop.data.*
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.lan.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.*
import java.net.InetAddress
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
    private val cleanup = mutableListOf<Saved>()

    @After fun clean() {
        cleanup.forEach { context.contentResolver.delete(it.uri, null, null) }
        dir.deleteRecursively()
    }

    @Test fun allCoversKeepPixelsAndRestoreFiles() {
        val preview = Previews(context)
        val data = "YajuDrop → 復元".toByteArray()
        val items = listOf(data.inputStream().stage(File(dir, "a"), "テスト.txt", "text/plain"),
            byteArrayOf().inputStream().stage(File(dir, "b"), "空", "application/octet-stream"))
        Preset.entries.forEach { preset ->
            val png = File(dir, preset.id)
            png.outputStream().use { out ->
                preset.png(context).use { OpenYjtp.encode(it, preset.id, items, out) }
            }
            val original = preset.image(context)
            assertTrue(preset.id, original.sameAs(preview.actual(png)))
            assertTrue(preset.id, original.sameAs(BitmapFactory.decodeFile(png.path)))
            val restored = png.inputStream().use { OpenYjtp.decode(it, File(dir, "out-${preset.id}")) }
            assertArrayEquals(data, restored[0].file.readBytes())
            assertEquals(0L, restored[1].file.length())
        }
    }

    @Test fun downloadsAreDistinctAndReadable() {
        val storage = Storage(context)
        val name = "yd-${UUID.randomUUID()}.txt"
        val contents = listOf("一", "二", "")
        val items = contents.mapIndexed { index, text ->
            Output(File(dir, index.toString()).apply { writeText(text) }, name, "text/plain", false)
        }
        val saved = storage.save(items, { _, _ -> }, {})
        cleanup.addAll(saved)
        assertEquals(name, saved.first().name)
        assertEquals(3, saved.map { it.name }.distinct().size)
        saved.forEachIndexed { i, result ->
            assertEquals(contents[i], context.contentResolver.openInputStream(result.uri)!!.reader().use { it.readText() })
        }
    }

    @Test fun keyStoreTlsAndLocalRegistration() = runBlocking {
        val identity = androidIdentity()
        val loopback = InetAddress.getByName("127.0.0.1")
        LocalServer(identity, "test", loopback, 0, {}, { false }, { throw it }).use { server ->
            server.start()
            val client = LocalClient(server.me, identity)
            val remote = client.register("127.0.0.1", server.me.port, identity.fingerprint)
            assertEquals(server.me, remote)
        }
    }

    @Test fun apkIconAndFallback() {
        val apk = File(context.applicationInfo.sourceDir)
        val preview = Previews(context)
        val entry = Entry("app.apk", "application/vnd.android.package-archive", apk.length(), ByteArray(32), 0)
        assertEquals(288, preview.part(Part(apk, entry)).width)
        val malformed = File(dir,"broken").apply { writeText("broken") }
        assertEquals(420, preview.part(Part(malformed, entry)).width)
    }
}
