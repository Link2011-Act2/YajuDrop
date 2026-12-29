package jp.linkserver.yajudrop

import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.yajudrop.container.*
import jp.linkserver.yajudrop.data.*
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.lan.*
import jp.linkserver.yajudrop.transfer.nearby.NearbyTransport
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

    @Test fun saveFailureRollsBackTheWholeGroup() {
        val storage = Storage(context)
        val prefix = "yd-${UUID.randomUUID()}"
        val items = List(2) { index ->
            val file = File(dir, "save-$index").apply { writeText("test") }
            Output(file, "$prefix-$index.txt", "text/plain", false)
        }
        assertThrows(IOException::class.java) {
            storage.save(items, { done, _ -> if (done > 4L) throw IOException("disk full") }, {})
        }
        context.contentResolver.query(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf("_id"), "_display_name LIKE ?", arrayOf("$prefix%"), null)!!.use {
            assertEquals(0, it.count)
        }
    }

    @Test fun nearbyAdvertiseAndDiscover() {
        val permissions = buildList {
            if (android.os.Build.VERSION.SDK_INT >= 31) addAll(listOf("BLUETOOTH_CONNECT", "BLUETOOTH_SCAN", "BLUETOOTH_ADVERTISE"))
            if (android.os.Build.VERSION.SDK_INT >= 33) add("NEARBY_WIFI_DEVICES") else add("ACCESS_FINE_LOCATION")
            if (android.os.Build.VERSION.SDK_INT >= 37) add("ACCESS_LOCAL_NETWORK")
        }
        Assume.assumeTrue(permissions.all {
            context.checkSelfPermission("android.permission.$it") == PackageManager.PERMISSION_GRANTED
        })
        runBlocking {
            for (receive in listOf(false, true)) {
                val transport = NearbyTransport(context, "YajuDrop-QA", {}, {}, { false }, {})
                try {
                    withTimeout(15000) { transport.start(receive) }
                    delay(500)
                } finally { transport.close() }
            }
        }
    }
}
