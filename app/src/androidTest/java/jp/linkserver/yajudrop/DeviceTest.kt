package jp.linkserver.yajudrop

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.tasks.Tasks
import jp.linkserver.yajudrop.container.*
import jp.linkserver.yajudrop.data.*
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.lan.*
import jp.linkserver.yajudrop.transfer.nearby.NearbyTransport
import jp.linkserver.yajudrop.ui.shareIntent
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

    @Test fun radioRequestFailuresMatchConnectionCallbacks() {
        fun request(status: Int) = runBlocking {
            Tasks.forException<Void>(ApiException(Status(status))).awaitConnectionRequest()
        }
        assertThrows(TransferStopped::class.java) { request(ConnectionsStatusCodes.STATUS_ENDPOINT_UNKNOWN) }
        assertThrows(Rejected::class.java) { request(ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED) }
        assertThrows(java.net.SocketTimeoutException::class.java) { request(CommonStatusCodes.TIMEOUT) }
        assertThrows(CancellationException::class.java) { runBlocking { Tasks.forCanceled<Void>().awaitConnectionRequest() } }
        runBlocking { Tasks.forResult<Void>(null).awaitConnectionRequest() }
    }

    @Test fun unclaimedRadioPayloadsReleaseDescriptors() {
        val file = File(dir, "orphan").apply { writeText("received") }
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            val incoming = Payload.fromFile(fd)
            val handle = checkNotNull(incoming.asFile()).asParcelFileDescriptor().fileDescriptor
            assertTrue(handle.valid())
            incoming.releaseReceived(context)
            assertFalse(handle.valid())
            assertEquals("received", file.readText())
        }
        val pipe = ParcelFileDescriptor.createPipe()
        pipe[1].use {
            pipe[0].use { reader ->
                val incoming = Payload.fromStream(reader)
                val handle = checkNotNull(incoming.asStream()?.asParcelFileDescriptor()).fileDescriptor
                assertTrue(handle.valid())
                incoming.releaseReceived(context)
                assertFalse(handle.valid())
            }
        }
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
            assertEquals(preset.id, original.width.toFloat() / original.height, preset.aspectRatio, .00001f)
            assertTrue(preset.id, original.sameAs(preview.actual(png)))
            assertTrue(preset.id, original.sameAs(BitmapFactory.decodeFile(png.path)))
            val restored = png.inputStream().use { OpenYjtp.decode(it, File(dir, "out-${preset.id}")) }
            assertArrayEquals(data, restored[0].file.readBytes())
            assertEquals(0L, restored[1].file.length())
        }
    }

    @Test fun nestedPngPreviewChecksTheDisplayPlaneBeforeDecoding() {
        val preview = Previews(context)
        val inner = "二重の表紙".byteInputStream().stage(File(dir, "data"), "text.txt", "text/plain")
        val png = File(dir, "nested")
        png.outputStream().use { out ->
            Preset.MUR.png(context).use { OpenYjtp.encode(it, "mur", listOf(inner), out) }
        }
        val nested = png.inputStream().use { it.stage(File(dir, "copy"), "image.png", "image/png") }
        assertTrue(Preset.MUR.image(context).sameAs(preview.part(nested).image()))
        RandomAccessFile(nested.file, "rw").use { it.seek(46); it.write(0) }
        assertSame(FilePreview.Generic, preview.part(nested))
    }

    @Test fun storageRejectsImpossibleLengthsWithoutAllocatingThem() {
        val storage = Storage(context)
        storage.checkSpace(0)
        storage.checkSpace(1)
        assertThrows(NoSpace::class.java) { storage.checkSpace(-1) }
        assertThrows(NoSpace::class.java) { storage.checkSpace(Long.MAX_VALUE) }
        assertTrue(dir.transferSpace() > 0L)
        assertTrue(File(dir, "new").transferSpace() > 0L)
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
        val intent = context.shareIntent(saved)
        assertEquals(Intent.ACTION_SEND_MULTIPLE, intent.action)
        assertEquals(3, intent.clipData!!.itemCount)
        assertEquals(0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        saved.forEachIndexed { i, result ->
            assertEquals(contents[i], context.contentResolver.openInputStream(result.uri)!!.reader().use { it.readText() })
        }
    }

    @Test fun sharePngAsAnUnmodifiedFile() {
        val file = File(dir, "container.png")
        val part = "test".byteInputStream().stage(File(dir, "in"), "test.txt", "text/plain")
        file.outputStream().use { OpenYjtp.encode(Preset.MUR.png(context), "mur", listOf(part), it) }
        val saved = Storage(context).save(listOf(Output(file, "yd-${UUID.randomUUID()}.png", "image/png", true)),
            { _, _ -> }, {})
        cleanup += saved
        val intent = context.shareIntent(saved)
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("application/octet-stream", intent.type)
        val uri = intent.clipData!!.getItemAt(0).uri
        assertEquals(saved.single().uri, uri)
        val result = context.contentResolver.openInputStream(uri)!!.use { OpenYjtp.decode(it, File(dir, "out")) }
        assertEquals("test", result.single().file.readText())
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

    private fun FilePreview.image() = (this as FilePreview.Image).bitmap

    @Test fun apkIconAndFallback() {
        val apk = File(context.applicationInfo.sourceDir)
        val preview = Previews(context)
        val entry = Entry("app.apk", "application/vnd.android.package-archive", apk.length(), ByteArray(32), 0)
        assertEquals(288, preview.part(Part(apk, entry)).image().width)
        val extracted = apk.copyTo(File(dir, "payload"))
        assertEquals(288, preview.part(Part(extracted, entry)).image().width)
        val malformed = File(dir,"broken").apply { writeText("broken") }
        assertSame(FilePreview.Generic, preview.part(Part(malformed, entry)))
    }

    @Suppress("DEPRECATION")
    @Test fun cancelledApkPreviewDiscardsThePartialCopy() {
        val apk = File(context.applicationInfo.sourceDir)
        val input = Source(android.net.Uri.fromFile(apk), "app.apk", "application/vnd.android.package-archive", apk.length())
        fun temporaryIcons() = context.cacheDir.listFiles().orEmpty()
            .filter { it.name.startsWith("icon-") && it.extension == "apk" }.toSet()
        val previous = temporaryIcons()
        var checks = 0
        val preview = Previews(context) {
            if (++checks == 2) throw CancellationException("File selection changed")
        }
        assertSame(FilePreview.Generic, preview.source(input.copy(size = Long.MAX_VALUE)))
        assertEquals(0, checks)
        assertThrows(CancellationException::class.java) { preview.source(input.copy(size = null)) }
        assertEquals(2, checks)
        assertEquals(previous, temporaryIcons())
        assertEquals(288, Previews(context).source(input).image().width)
        assertEquals(previous, temporaryIcons())
    }

    @Test fun isolatedPdfPreviewRecoversAfterInvalidDocument() {
        val info = context.packageManager.getServiceInfo(
            android.content.ComponentName(context, PdfPreviewService::class.java), 0
        )
        assertFalse(info.exported)
        assertTrue(info.flags and android.content.pm.ServiceInfo.FLAG_ISOLATED_PROCESS != 0)
        val preview = Previews(context)
        val file = File(dir, "incoming")
        fun thumbnail(): FilePreview {
            val entry = Entry("表示.pdf", "application/pdf", file.length(), ByteArray(32), 0)
            return preview.part(Part(file, entry))
        }
        file.writeText("%PDF-1.7\n")
        assertSame(FilePreview.Generic, thumbnail())
        // A full-size page must not travel as a bitmap in a Binder transaction.
        val pdf = android.graphics.pdf.PdfDocument()
        try {
            val page = pdf.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(800, 800, 1).create())
            page.canvas.drawColor(android.graphics.Color.BLUE)
            pdf.finishPage(page)
            file.outputStream().use(pdf::writeTo)
        } finally { pdf.close() }
        val page = thumbnail().image()
        assertEquals(640, page.width)
        assertEquals(640, page.height)
        assertEquals(android.graphics.Color.BLUE, page.getPixel(639, 639))
    }

    @Test fun previewPdfFirstPageAndFullAspectRatioImage() {
        val file = File(dir, "document")
        val pdf = android.graphics.pdf.PdfDocument()
        try {
            listOf(android.graphics.Color.GREEN, android.graphics.Color.RED).forEachIndexed { i, color ->
                val page = pdf.startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(300, 150, i + 1).create())
                page.canvas.drawColor(color)
                pdf.finishPage(page)
            }
            file.outputStream().use(pdf::writeTo)
        } finally { pdf.close() }
        val preview = Previews(context)
        val entry = Entry("表紙.pdf", "application/pdf", file.length(), ByteArray(32), 0)
        val page = preview.part(Part(file, entry)).image()
        assertEquals(640, page.width)
        assertEquals(320, page.height)
        assertEquals(android.graphics.Color.GREEN, page.getPixel(300, 150))
        val photo = context.assets.open("presets/akira.jpg").use { it.stage(File(dir, "photo"), "画像.jpg", "image/jpeg") }
        val thumbnail = preview.part(photo).image()
        assertEquals(640, thumbnail.width)
        assertEquals(528f / 720, thumbnail.height.toFloat() / thumbnail.width, .002f)
    }

    @Test fun videoThumbnailAndEmbeddedAlbumArt() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        fun pixel(name: String, mime: String): Int {
            val part = assets.open(name).use { it.stage(File(dir, "media"), name, mime) }
            val image = Previews(context).part(part).image()
            return image.getPixel(image.width / 2, image.height / 2)
        }
        val frame = pixel("blue.mp4", "video/mp4")
        assertTrue(android.graphics.Color.blue(frame) > 220 && android.graphics.Color.red(frame) < 40)
        val art = pixel("silence.mp3", "audio/mpeg")
        assertTrue(android.graphics.Color.red(art) > 220 && android.graphics.Color.blue(art) < 40)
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
            if (android.os.Build.VERSION.SDK_INT >= 33) add("NEARBY_WIFI_DEVICES")
            else addAll(listOf("ACCESS_COARSE_LOCATION", "ACCESS_FINE_LOCATION", "READ_EXTERNAL_STORAGE"))
            if (android.os.Build.VERSION.SDK_INT >= 37) add("ACCESS_LOCAL_NETWORK")
        }
        Assume.assumeTrue(permissions.all {
            context.checkSelfPermission("android.permission.$it") == PackageManager.PERMISSION_GRANTED
        })
        // Android 10 grants location only while the test app is visible. A blank
        // activity avoids starting MainActivity's own Nearby listener in this test.
        ActivityScenario.launch(ComponentActivity::class.java).use {
            runBlocking {
                val transport = NearbyTransport(context, "YajuDrop-QA", {}, {}, offer = { false }, withdraw = { false })
                try {
                    withTimeout(15000) { transport.start() }
                    repeat(2) {
                        withTimeout(15000) { transport.discover() }
                        assertTrue(transport.scanning)
                        delay(500)
                        transport.stopDiscovery()
                        assertFalse(transport.scanning)
                    }
                } finally { transport.close() }
            }
        }
    }
}
