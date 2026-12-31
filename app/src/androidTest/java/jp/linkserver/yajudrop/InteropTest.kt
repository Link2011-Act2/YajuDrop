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

    private fun mode(route: Route) = rule.onNode(hasText(rule.activity.getString(route.titleRes)) and isSelectable())

    @Test fun clipboardToSelectedLanPeer() {
        val args = InstrumentationRegistry.getArguments()
        val host = args.getString("messageIP") ?: return
        val stock = args.getString("stock") == "true"
        val app = rule.activity.application as YajuDrop
        val options = app.prefs.options.value
        try {
            rule.runOnUiThread {
                app.prefs.update(options.copy(automatic = false, route = Route.LAN, plainExternal = true))
                app.paste(android.content.ClipData.newPlainText(null, "YajuDrop テスト 123"))
            }
            val registered = AtomicReference<Peer?>()
            if (stock) {
                rule.waitUntil(15000) { app.files.value.preview != null && app.hub.lanState.value.local != null }
                rule.runOnUiThread { app.hub.connect(host, PORT) { if (!it.yaju) registered.set(it) } }
            }
            fun target() = registered.get() ?: app.hub.lanState.value.peers.singleOrNull {
                it.address == host && it.yaju != stock
            }
            rule.waitUntil(30000) { target() != null && app.files.value.preview != null }
            rule.runOnUiThread { app.begin(Action.SEND, checkNotNull(target())) }
            rule.waitUntil(90000) { app.frame.value?.phase?.ended == true }
            assertEquals(app.frame.value?.error, Phase.DONE, app.frame.value?.phase)
            assertEquals(!stock, app.frame.value!!.cover != null)
        } finally {
            rule.runOnUiThread { app.cancel(); app.dismiss(); app.clearSelection(); app.prefs.update(options) }
        }
    }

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
            app.prefs.update(options.copy(alias = "YajuDrop-QA", automatic = false, route = Route.LAN, history = false))
            marker.writeText("LAN round-trip")
            binary.outputStream().use { out ->
                val bytes = ByteArray(65536) { it.toByte() }
                repeat(512) { out.write(bytes) }
            }
            rows += Storage(app).save(listOf(Output(marker, marker.name, "text/plain", false),
                Output(binary, binary.name, BINARY, false)), { _, _ -> }, {})
            rule.runOnUiThread { app.select(rows.map { it.uri }) }
            rule.waitUntil(15000) { app.hub.lanState.value.local?.alias == "YajuDrop-QA" && app.files.value.preview != null }
            mode(Route.LAN).assertIsSelected()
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
        val port = args.getString("receiverPort")?.toInt() ?: PORT
        require(port in 1..65535)
        Assume.assumeNotNull(host)
        val app = rule.activity.application as YajuDrop
        val options = app.prefs.options.value
        val src = File(app.cacheDir, "interop-${UUID.randomUUID()}.txt")
        val marker = "YajuDrop・LocalSend v2\n" + UUID.randomUUID()
        src.writeText(marker)
        val rows = mutableListOf<Saved>()
        try {
            val senderAlias = args.getString("localAlias") ?: options.alias
            rule.runOnUiThread {
                app.prefs.update(options.copy(alias = senderAlias, automatic = false, route = Route.LAN, history = false,
                    saveReceivedPng = true))
            }
            fun waitForListeners() {
                rule.waitUntil(20_000) {
                    app.hub.lanState.value.local?.alias == senderAlias &&
                        app.hub.quickState.value.ready
                }
            }
            val row = Storage(app).save(listOf(Output(src, src.name, "text/plain", false)), { _, _ -> }, {}).single()
            rows += row
            rule.runOnUiThread { app.select(listOf(row.uri)) }
            waitForListeners()
            rule.waitUntil(12000) { app.files.value.preview != null }
            mode(Route.LAN).assertIsSelected()
            // Use a nearly square preset so a fixed landscape frame cannot pass this check.
            if (rule.onAllNodesWithContentDescription(app.getString(Preset.MUR.titleRes)).fetchSemanticsNodes().isEmpty()) {
                rule.onNode(hasScrollToIndexAction()).performScrollToIndex(Preset.MUR.ordinal)
            }
            rule.onNodeWithContentDescription(app.getString(Preset.MUR.titleRes)).performClick().assertIsSelected()
            fun receiver() = app.hub.lanState.value.peers.firstOrNull { it.address == host && it.port == port }
            if (args.getString("discovery") == "true") {
                rule.waitUntil(35000) { receiver() != null }
                val remote = checkNotNull(receiver())
                assertEquals("YajuDrop-QA", remote.alias)
                rule.onNodeWithText("$host:$port").performScrollTo().performClick()
                rule.onNodeWithText("YajuDrop-QA に送信").assertDoesNotExist()
            } else {
                rule.onNodeWithText("IPアドレスで接続").performScrollTo().performClick()
                rule.onNode(hasSetTextAction()).performTextInput("$host:$port")
                rule.onNodeWithText("接続").performClick()
                rule.waitUntil(15000) { rule.onAllNodesWithText("YajuDrop-QA に送信").fetchSemanticsNodes().isNotEmpty() }
                val peer = checkNotNull(receiver())
                rule.onNodeWithText("$host\n端末ID  ${peer.fingerprint.take(12).chunked(4).joinToString(" ")}").assertIsDisplayed()
                rule.onNodeWithText("送信").performClick()
            }
            rule.waitUntil(100000) { app.frame.value?.phase?.ended == true }
            assertEquals(app.frame.value?.error, Phase.DONE, app.frame.value?.phase)
            assertEquals(Preset.MUR.aspectRatio, checkNotNull(app.frame.value?.coverRatio), .001f)
            assertTrue(app.frame.value!!.encodedCopies.isEmpty())
            rule.onNodeWithText("閉じる").performScrollTo().performClick()
            waitForListeners()
            if (args.getString("dual") == "true") {
                rule.runOnUiThread { app.select(listOf(row.uri)) }
                rule.waitUntil(10000) { app.files.value.preview != null }
                mode(Route.QUICK_SHARE).performClick()
                rule.waitUntil(18000) { app.hub.quickState.value.ready }
                mode(Route.QUICK_SHARE).assertIsSelected()
                assertTrue(app.hub.lanState.value.ready)
            }
            rule.waitUntil(130000) { app.hub.incoming.value != null }
            val request = app.hub.incoming.value!!
            assertEquals(Route.LAN, request.peer.route)
            assertEquals(args.getString("returnIP", host), request.peer.address)
            assertEquals("YajuDrop-QA", request.peer.alias)
            assertTrue(request.names.single().matches(Regex("YajuDrop-[a-f0-9]{8}\\.png")))
            rule.onNodeWithText("受信").performClick()
            rule.waitUntil(20000) { app.frame.value?.phase?.ended == true }
            assertEquals(app.frame.value?.error, Phase.DONE, app.frame.value?.phase)
            assertEquals(Preset.MUR.aspectRatio, checkNotNull(app.frame.value?.coverRatio), .001f)
            rows += app.frame.value!!.encodedCopies
            assertEquals(1, app.frame.value!!.encodedCopies.size)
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
