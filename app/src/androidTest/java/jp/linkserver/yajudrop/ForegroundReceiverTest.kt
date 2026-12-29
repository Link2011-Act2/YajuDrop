package jp.linkserver.yajudrop

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import jp.linkserver.yajudrop.container.*
import jp.linkserver.yajudrop.data.*
import jp.linkserver.yajudrop.session.*
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.lan.*
import jp.linkserver.yajudrop.transfer.nearby.NearbyTransport
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Requires a private IPv4 network and the permissions for both transports. */
@RunWith(AndroidJUnit4::class)
class ForegroundReceiverTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private lateinit var app: YajuDrop
    private lateinit var previous: Options
    private val cleanup = mutableListOf<Saved>()
    private val nonce = UUID.randomUUID().toString().take(8)

    @Before fun prepare() {
        app = rule.activity.application as YajuDrop
        previous = app.prefs.options.value
        rule.runOnUiThread {
            app.prefs.update(previous.copy(route = Route.LAN, history = false, retainPng = false))
        }
        rule.waitUntil(12000) { app.hub.state.value.local != null }
    }

    @After fun restore() {
        rule.runOnUiThread {
            app.cancel()
            app.hub.dismiss()
            app.dismiss()
            app.clearSelection()
            app.prefs.update(previous)
        }
        cleanup.forEach { app.contentResolver.delete(it.uri, null, null) }
    }

    @Test fun tabsConfigurationAndBackground() {
        rule.onNodeWithText("受信待機中").assertIsDisplayed()
        rule.onNodeWithContentDescription("端末情報").performClick()
        val local = app.hub.state.value.local!!
        rule.onNodeWithText("${local.address}:${local.port}", substring = true).assertIsDisplayed()
        rule.onNodeWithText("閉じる").performClick()
        val listener = app.hub.connection!!
        rule.onNodeWithText("変換").performClick()
        rule.onNodeWithText("履歴").performClick()
        rule.onNodeWithContentDescription("設定").performClick()
        rule.activityRule.scenario.recreate()
        rule.waitForIdle()
        assertSame(listener, app.hub.connection)
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertFalse(app.visible)
        assertNull(app.hub.connection)
        assertNull(app.hub.state.value.local)
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        rule.waitUntil(12000) { app.hub.state.value.local != null }
        assertNotSame(listener, app.hub.connection)
        rule.onNodeWithContentDescription("戻る").performClick()
        rule.onNodeWithText("転送").performClick()
        rule.onNodeWithText("受信待機中").assertIsDisplayed()
    }

    @Test fun nearbyRemainsAvailableBetweenScans() {
        val test = File(app.cacheDir, "near-$nonce.txt").apply { writeText("Nearby") }
        try {
            val saved = Storage(app).save(listOf(Output(test, test.name, "text/plain", false)), { _, _ -> }, {}).single()
            cleanup += saved
            rule.onNodeWithText("Nearby").performClick()
            rule.waitUntil(15000) { app.hub.connection is NearbyTransport }
            val nearby = app.hub.connection as NearbyTransport
            assertFalse(nearby.scanning)
            rule.onNodeWithText("受信待機中").assertIsDisplayed()
            rule.runOnUiThread { app.select(listOf(saved.uri)) }
            rule.waitUntil(8000) { nearby.scanning }
            rule.onNodeWithText("変換").performClick()
            rule.waitUntil(3000) { !nearby.scanning }
            assertSame(nearby, app.hub.connection)
            rule.onNodeWithText("転送").performClick()
            rule.waitUntil(8000) { nearby.scanning }
            rule.onNodeWithContentDescription("選択を解除").performScrollTo().performClick()
            rule.waitUntil(3000) { !nearby.scanning }
            assertSame(nearby, app.hub.connection)
            rule.onNodeWithText("LocalSend").performClick()
            rule.waitUntil(12000) { app.hub.state.value.local != null }
            rule.onNodeWithText("受信待機中").assertIsDisplayed()
        } finally {
            test.delete()
        }
    }

    @Test fun rapidSwitchesAndRenameKeepOnlyTheLatestListener() {
        rule.mainClock.autoAdvance = false
        try {
            repeat(3) {
                rule.onNodeWithText("Nearby").performClick()
                rule.mainClock.advanceTimeBy(64)
                rule.onNodeWithText("LocalSend").performClick()
                rule.mainClock.advanceTimeBy(64)
            }
        } finally {
            rule.mainClock.autoAdvance = true
        }
        rule.waitUntil(12000) { app.hub.state.value.local != null }
        assertTrue(app.hub.connection is LanTransport)
        val renamed = "Receiver-$nonce"
        rule.onNodeWithContentDescription("設定").performClick()
        rule.runOnUiThread { app.prefs.update(app.prefs.options.value.copy(alias = renamed)) }
        rule.waitUntil(12000) { app.hub.state.value.local?.alias == renamed }
        rule.onNodeWithContentDescription("戻る").performClick()
        rule.onNodeWithText(renamed).assertIsDisplayed()
        rule.onNodeWithText("LocalSend").assertIsSelected()
        rule.onNodeWithText("受信待機中").assertIsDisplayed()
    }

    @Test fun rejectThenAcceptDuringOtherTasks() {
        val local = app.hub.state.value.local!!
        val alias = "Sender-$nonce"
        val sender = LocalClient(local.copy(alias = alias), androidIdentity())
        val approved = CountDownLatch(1)
        val upload = CountDownLatch(1)
        val events = object : TransferEvents {
            override fun bytes(done: Long, total: Long) {
                if (done == 0L) {
                    approved.countDown()
                    check(upload.await(10, TimeUnit.SECONDS))
                }
            }
            override fun preset(id: String) {}
            override suspend fun confirm(alias: String, digits: String) = false
        }
        val marker = "YajuDrop・$nonce"
        val dir = File(app.cacheDir, "foreground-$nonce").apply { mkdirs() }
        val png = File(dir, "YajuDrop-$nonce.png")
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        fun send() = scope.async {
            sender.send(app.hub.state.value.local!!, Outgoing(png, Preset.MUR.id, png.name), events)
        }
        try {
            val item = marker.byteInputStream().stage(File(dir, "source"), "$nonce.txt", "text/plain")
            png.outputStream().use { output ->
                Preset.MUR.png(app).use { OpenYjtp.encode(it, Preset.MUR.id, listOf(item), output) }
            }
            val selected = Storage(app).save(listOf(Output(item.file, "selected-$nonce.txt", "text/plain", false)),
                { _, _ -> }, {}).single()
            cleanup += selected
            rule.runOnUiThread { app.select(listOf(selected.uri)) }
            rule.waitUntil(8000) { app.files.value.preview != null }
            rule.onNodeWithText("履歴").performClick()
            val interrupted = send()
            rule.waitUntil(10000) { app.hub.incoming.value?.peer?.alias == alias }
            val stale = app.hub.incoming.value!!
            rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            rule.waitUntil(5000) { interrupted.isCompleted }
            assertTrue(interrupted.isCancelled)
            assertNull(app.hub.incoming.value)
            rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            rule.waitUntil(12000) { app.hub.state.value.local != null }
            val first = send()
            rule.waitUntil(10000) { app.hub.incoming.value?.peer?.alias == alias }
            rule.runOnUiThread { app.accept(stale) }
            assertNull(app.frame.value)
            assertFalse(first.isCompleted)
            rule.onNodeWithText(alias).assertIsDisplayed()
            rule.onNodeWithText("拒否").performClick()
            rule.waitUntil(5000) { first.isCompleted }
            assertTrue(runCatching { runBlocking { first.await() } }.exceptionOrNull() is Rejected)
            assertNull(app.frame.value)
            rule.onNodeWithText("変換").performClick()
            val second = send()
            rule.waitUntil(10000) { app.hub.incoming.value?.peer?.alias == alias }
            rule.onNodeWithText(alias).assertIsDisplayed()
            rule.onNodeWithText("受信").performClick()
            assertTrue(approved.await(8, TimeUnit.SECONDS))
            val active = app.hub.connection!!
            rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            assertSame(active, app.hub.connection)
            upload.countDown()
            runBlocking { withTimeout(8000) { second.await() } }
            rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            rule.waitUntil(20000) { app.frame.value?.phase?.ended == true }
            assertEquals(app.frame.value?.error, Phase.DONE, app.frame.value?.phase)
            val result = app.frame.value!!.saved.single()
            cleanup += result
            rule.waitUntil(12000) { app.hub.state.value.local != null && app.hub.connection !== active }
            assertEquals(marker, app.contentResolver.openInputStream(result.uri)!!.reader().use { it.readText() })
            rule.onNodeWithText("閉じる").performScrollTo().performClick()
            rule.onNodeWithText(selected.name).performScrollTo().assertIsDisplayed()
            assertEquals(selected.uri, app.files.value.sources.single().uri)
            assertEquals(local.alias, app.hub.state.value.local?.alias)
        } finally {
            upload.countDown()
            scope.cancel()
            dir.deleteRecursively()
        }
    }
}
