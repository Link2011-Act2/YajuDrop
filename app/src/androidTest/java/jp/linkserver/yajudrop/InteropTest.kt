package jp.linkserver.yajudrop

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.yajudrop.data.*
import jp.linkserver.yajudrop.session.*
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.lan.PORT
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Run only with a cooperating official LocalSend receiver. No user files are sent.
 * The receiving operator accepts the generated PNG and sends it back for a byte comparison.
 */
@RunWith(AndroidJUnit4::class)
class InteropTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun sendBundleToYajuDrop() {
        val args = InstrumentationRegistry.getArguments()
        val host = args.getString("yajuIP")
        val alias = args.getString("yajuAlias")
        Assume.assumeNotNull(host, alias)
        val app = rule.activity.application as YajuDrop
        val options = app.prefs.options.value
        val marker = File(app.cacheDir, "YajuDrop-LAN-動作確認.txt")
        val binary = File(app.cacheDir, "YajuDrop-LAN-test.bin")
        val rows = mutableListOf<Saved>()
        try {
            app.prefs.update(options.copy(alias = "YajuDrop-QA", route = Route.LAN, history = false, retainPng = false))
            marker.writeText("LAN round-trip")
            binary.outputStream().use { out ->
                val bytes = ByteArray(65536) { it.toByte() }
                repeat(512) { out.write(bytes) }
            }
            rows += Storage(app).save(listOf(Output(marker, marker.name, "text/plain", false),
                Output(binary, binary.name, BINARY, false)), { _, _ -> }, {})
            rule.runOnUiThread {
                app.select(rows.map { it.uri })
                app.hub.start(false)
            }
            rule.waitUntil(15000) { app.hub.state.value.local != null && app.files.value.preview != null }
            val peer = AtomicReference<Peer?>()
            rule.runOnUiThread { app.hub.connect(host!!, PORT) { peer.set(it) } }
            rule.waitUntil(12000) { peer.get() != null }
            assertEquals(alias, peer.get()!!.alias)
            rule.runOnUiThread { app.begin(Action.SEND, peer.get()!!) }
            rule.waitUntil(150000) { app.frame.value?.phase?.ended == true }
            assertEquals(app.frame.value?.error, Phase.DONE, app.frame.value?.phase)
        } finally {
            rule.runOnUiThread { app.cancel(); app.hub.stop(); app.dismiss(); app.clearSelection() }
            app.prefs.update(options)
            rows.forEach { app.contentResolver.delete(it.uri, null, null) }
            marker.delete()
            binary.delete()
        }
    }

    @Test fun exchangeWithOfficialClient() {
        val args = InstrumentationRegistry.getArguments()
        val host = args.getString("receiverIP")
        Assume.assumeNotNull(host)
        val app = rule.activity.application as YajuDrop
        val options = app.prefs.options.value
        val src = File(app.cacheDir, "interop-${UUID.randomUUID()}.txt")
        val marker = "YajuDrop・LocalSend v2\n" + UUID.randomUUID()
        src.writeText(marker)
        val rows = mutableListOf<Saved>()
        try {
            app.prefs.update(options.copy(route = Route.LAN, history = false, retainPng = false))
            val row = Storage(app).save(listOf(Output(src, src.name, "text/plain", false)), { _, _ -> }, {}).single()
            rows += row
            rule.runOnUiThread {
                app.select(listOf(row.uri))
                app.hub.start(false)
            }
            rule.waitUntil(12000) { app.hub.state.value.local != null && app.files.value.preview != null }
            val peer = AtomicReference<Peer?>()
            val automatic = args.getString("discovery") == "true"
            if (!automatic) rule.runOnUiThread { app.hub.connect(host!!, PORT) { peer.set(it) } }
            rule.waitUntil(35000) {
                if (automatic) peer.set(app.hub.state.value.peers.firstOrNull { it.address == host })
                peer.get() != null
            }
            assertEquals("YajuDrop-QA", peer.get()!!.alias)
            rule.runOnUiThread { app.begin(Action.SEND, peer.get()!!) }
            rule.waitUntil(100000) { app.frame.value?.phase?.ended == true }
            assertEquals(app.frame.value?.error, Phase.DONE, app.frame.value?.phase)
            rule.onNodeWithText("閉じる").performScrollTo().performClick()
            rule.onNodeWithText("受信を待つ").performScrollTo().performClick()
            rule.waitUntil(130000) { app.hub.incoming.value != null }
            val request = app.hub.incoming.value!!
            assertEquals(args.getString("returnIP", host), request.peer.address)
            assertEquals("YajuDrop-QA", request.peer.alias)
            assertTrue(request.names.single().matches(Regex("YajuDrop-[a-f0-9]{8}\\.png")))
            rule.onNodeWithText("受信").performClick()
            rule.waitUntil(20000) { app.frame.value?.phase?.ended == true }
            assertEquals(app.frame.value?.error, Phase.DONE, app.frame.value?.phase)
            val result = app.frame.value!!.saved.single()
            rows += result
            val text = app.contentResolver.openInputStream(result.uri)!!.bufferedReader().use { it.readText() }
            assertEquals(marker, text)
        } finally {
            rule.runOnUiThread { app.cancel(); app.hub.stop(); app.dismiss(); app.clearSelection() }
            app.prefs.update(options)
            rows.forEach { app.contentResolver.delete(it.uri, null, null) }
            src.delete()
        }
    }
}
