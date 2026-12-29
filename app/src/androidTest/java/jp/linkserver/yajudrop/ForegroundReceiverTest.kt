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
            app.prefs.update(previous.copy(route = Route.LAN, history = false, retainPng = false, quickShare = false))
        }
        waitForBoth()
    }

    private fun waitForBoth() {
        rule.waitUntil(18000) {
            app.hub.lanState.value.local != null && app.hub.nearbyState.value.ready
        }
        assertTrue(app.hub.connection(Route.LAN) is LanTransport)
        assertTrue(app.hub.connection(Route.NEARBY) is NearbyTransport)
    }

    // Discovered peers also have a transport subtitle. Match only the route selector.
    private fun mode(route: Route) = rule.onNode(hasText(route.title) and isSelectable())

    private fun selectFile() {
        val test = File(app.cacheDir, "near-$nonce.txt").apply { writeText("Nearby") }
        try {
            val saved = Storage(app).save(listOf(Output(test, test.name, "text/plain", false)), { _, _ -> }, {}).single()
            cleanup += saved
            rule.runOnUiThread { app.select(listOf(saved.uri)) }
            rule.waitUntil(8000) { app.files.value.preview != null }
        } finally {
            test.delete()
        }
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
        val local = app.hub.lanState.value.local!!
        rule.onNodeWithText("${local.address}:${local.port}", substring = true).assertIsDisplayed()
        rule.onNodeWithText("閉じる").performClick()
        val listener = app.hub.connection(Route.LAN)!!
        val nearby = app.hub.connection(Route.NEARBY)!!
        rule.onNodeWithText("変換").performClick()
        rule.onNodeWithText("履歴").performClick()
        rule.onNodeWithContentDescription("設定").performClick()
        rule.activityRule.scenario.recreate()
        rule.waitForIdle()
        assertSame(listener, app.hub.connection(Route.LAN))
        assertSame(nearby, app.hub.connection(Route.NEARBY))
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertFalse(app.visible)
        assertNull(app.hub.connection(Route.LAN))
        assertNull(app.hub.connection(Route.NEARBY))
        assertNull(app.hub.lanState.value.local)
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        waitForBoth()
        assertNotSame(listener, app.hub.connection(Route.LAN))
        assertNotSame(nearby, app.hub.connection(Route.NEARBY))
        rule.onNodeWithContentDescription("戻る").performClick()
        rule.onNodeWithText("転送").performClick()
        rule.onNodeWithText("受信待機中").assertIsDisplayed()
    }

    @Test fun onlySendersChooseARouteAndBothReceiversStayOpen() {
        val lan = app.hub.connection(Route.LAN)!!
        val nearby = app.hub.connection(Route.NEARBY) as NearbyTransport
        mode(Route.LAN).assertDoesNotExist()
        mode(Route.NEARBY).assertDoesNotExist()
        assertFalse(nearby.scanning)
        selectFile()
        mode(Route.LAN).assertIsSelected()
        mode(Route.NEARBY).performClick()
        rule.waitUntil(8000) { nearby.scanning }
        rule.onNodeWithText("変換").performClick()
        rule.waitUntil(3000) { !nearby.scanning }
        assertSame(nearby, app.hub.connection(Route.NEARBY))
        rule.onNodeWithText("転送").performClick()
        rule.waitUntil(8000) { nearby.scanning }
        mode(Route.LAN).performClick()
        rule.waitUntil(3000) { !nearby.scanning }
        rule.onNodeWithText("IPアドレスで接続").performScrollTo().performClick()
        rule.onNode(hasSetTextAction()).performTextInput("999.0.0.1")
        rule.onNodeWithText("接続").performClick()
        rule.waitUntil(4000) { app.hub.lanState.value.warning != null }
        rule.onNodeWithContentDescription("端末を再検索").performScrollTo().performClick()
        rule.waitUntil(4000) { app.hub.lanState.value.warning == null }
        rule.onNodeWithContentDescription("選択を解除").performScrollTo().performClick()
        assertSame(lan, app.hub.connection(Route.LAN))
        assertSame(nearby, app.hub.connection(Route.NEARBY))
        mode(Route.LAN).assertDoesNotExist()
        mode(Route.NEARBY).assertDoesNotExist()
        rule.onNodeWithText("受信待機中").assertIsDisplayed()
    }

    @Test fun oneUnavailableRouteDoesNotDisableTheOther() {
        val lan = app.hub.connection(Route.LAN)
        rule.runOnUiThread { app.hub.listen(setOf(Route.LAN), null) }
        assertSame(lan, app.hub.connection(Route.LAN))
        assertNull(app.hub.connection(Route.NEARBY))
        rule.onNodeWithText("LocalSendで受信待機中").assertIsDisplayed()
        rule.runOnUiThread { app.hub.listen(Route.entries.toSet(), null) }
        waitForBoth()
        val nearby = app.hub.connection(Route.NEARBY)
        rule.runOnUiThread { app.hub.listen(setOf(Route.NEARBY), null) }
        assertNull(app.hub.connection(Route.LAN))
        assertSame(nearby, app.hub.connection(Route.NEARBY))
        rule.onNodeWithText("Nearbyで受信待機中").assertIsDisplayed()
    }

    @Test fun quickShareOptInPersistsAndStopsWithoutReplacingLan() {
        val hub = app.hub
        val lan = hub.connection(Route.LAN)
        assertFalse(Options().quickShare)
        assertNull(hub.connection(Route.QUICK_SHARE))
        selectFile()
        mode(Route.QUICK_SHARE).assertDoesNotExist()
        rule.onNodeWithContentDescription("設定").performClick()
        rule.onNodeWithText("Quick Share互換").performScrollTo().performClick()
        rule.waitUntil(20_000) { hub.quickState.value.ready && hub.nearbyState.value.ready }
        assertTrue(Preferences(app).options.value.quickShare)
        assertSame(lan, hub.connection(Route.LAN))
        val quick = hub.connection(Route.QUICK_SHARE) as RadioTransport
        val nearby = hub.connection(Route.NEARBY) as RadioTransport
        assertFalse(quick.scanning)
        rule.onNodeWithContentDescription("戻る").performClick()
        rule.onNodeWithText("実験的").assertIsDisplayed()
        mode(Route.QUICK_SHARE).performClick()
        rule.waitUntil(8_000) { quick.scanning && !nearby.scanning }
        mode(Route.NEARBY).performClick()
        rule.waitUntil(8_000) { nearby.scanning && !quick.scanning }
        mode(Route.QUICK_SHARE).performClick()
        rule.waitUntil(8_000) { quick.scanning && !nearby.scanning }
        assertSame(nearby, hub.connection(Route.NEARBY))
        assertSame(lan, hub.connection(Route.LAN))
        assertEquals(Route.QUICK_SHARE, Preferences(app).options.value.route)
        rule.activityRule.scenario.recreate()
        mode(Route.QUICK_SHARE).assertIsSelected()
        assertSame(quick, hub.connection(Route.QUICK_SHARE))
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertFalse(quick.scanning)
        assertNull(hub.connection(Route.QUICK_SHARE))
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        waitForBoth()
        rule.waitUntil(20_000) { hub.quickState.value.ready }
        assertNotSame(quick, hub.connection(Route.QUICK_SHARE))

        rule.onNodeWithContentDescription("設定").performClick()
        rule.onNodeWithText("Quick Share互換").performScrollTo().performClick()
        rule.waitUntil(10_000) { hub.connection(Route.QUICK_SHARE) == null && !hub.quickState.value.starting }
        waitForBoth()
        val stored = Preferences(app).options.value
        assertFalse(stored.quickShare)
        assertEquals(Route.LAN, stored.route)
        rule.onNodeWithContentDescription("戻る").performClick()
        mode(Route.QUICK_SHARE).assertDoesNotExist()
        mode(Route.LAN).assertIsSelected()
    }

    @Test fun unavailableQuickShareRestoresIndependentNearbyAdvertising() {
        val hub = app.hub
        val lan = hub.connection(Route.LAN)
        rule.runOnUiThread { app.prefs.update(app.prefs.options.value.copy(quickShare = true)) }
        rule.waitUntil(20_000) { hub.quickState.value.ready && hub.nearbyState.value.ready }
        val shared = hub.connection(Route.NEARBY)
        rule.runOnUiThread { hub.listen(setOf(Route.LAN, Route.NEARBY), null) }
        waitForBoth()
        assertTrue(app.prefs.options.value.quickShare)
        assertNull(hub.connection(Route.QUICK_SHARE))
        val independent = hub.connection(Route.NEARBY)
        assertNotSame(shared, independent)
        rule.runOnUiThread { hub.listen(setOf(Route.LAN, Route.NEARBY), null) }
        assertSame(independent, hub.connection(Route.NEARBY))
        rule.runOnUiThread { hub.listen(Route.entries.toSet(), null) }
        rule.waitUntil(20_000) { hub.quickState.value.ready && hub.nearbyState.value.ready }
        assertNotSame(independent, hub.connection(Route.NEARBY))
        assertSame(lan, hub.connection(Route.LAN))
    }

    @Test fun rapidSwitchesPreserveBothListenersAndRenamingRefreshesBoth() {
        val originalLan = app.hub.connection(Route.LAN)
        val originalNearby = app.hub.connection(Route.NEARBY)
        selectFile()
        mode(Route.NEARBY).assertIsDisplayed()
        rule.mainClock.autoAdvance = false
        try {
            repeat(3) {
                mode(Route.NEARBY).performClick()
                rule.mainClock.advanceTimeBy(64)
                mode(Route.LAN).performClick()
                rule.mainClock.advanceTimeBy(64)
            }
        } finally {
            rule.mainClock.autoAdvance = true
        }
        waitForBoth()
        assertSame(originalLan, app.hub.connection(Route.LAN))
        assertSame(originalNearby, app.hub.connection(Route.NEARBY))
        mode(Route.LAN).assertIsSelected()
        rule.onNodeWithContentDescription("選択を解除").performScrollTo().performClick()
        val renamed = "Receiver-$nonce"
        rule.onNodeWithContentDescription("設定").performClick()
        rule.runOnUiThread { app.prefs.update(app.prefs.options.value.copy(alias = renamed)) }
        rule.waitUntil(12000) { app.hub.lanState.value.local?.alias == renamed }
        rule.onNodeWithContentDescription("戻る").performClick()
        waitForBoth()
        assertNotSame(originalLan, app.hub.connection(Route.LAN))
        assertNotSame(originalNearby, app.hub.connection(Route.NEARBY))
        rule.onNodeWithText(renamed).assertIsDisplayed()
        rule.onNodeWithText("受信待機中").assertIsDisplayed()
    }

    @Test fun rejectThenAcceptDuringOtherTasks() = exerciseLocalSend(quickShare = false)

    @Test fun pendingLocalSendProtectsTheLinkUntilTheDecision() = exerciseLocalSend(quickShare = true)

    private fun exerciseLocalSend(quickShare: Boolean) {
        fun waitForRadios() {
            waitForBoth()
            if (quickShare) rule.waitUntil(20_000) { app.hub.quickState.value.ready }
        }
        if (quickShare) {
            rule.runOnUiThread { app.prefs.update(app.prefs.options.value.copy(quickShare = true)) }
            waitForRadios()
        }
        val local = app.hub.lanState.value.local!!
        val alias = "Sender-$nonce"
        val sender = LocalClient(local.copy(alias = alias), androidIdentity())
        val approved = CountDownLatch(1)
        val upload = CountDownLatch(1)
        val events = object : TransferEvents {
            override fun bytes(done: Long, total: Long, highBandwidth: Boolean?) {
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
            sender.send(app.hub.lanState.value.local!!, Outgoing(png, Preset.MUR.id, png.name), events)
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
            mode(Route.NEARBY).performClick()
            rule.onNodeWithText("履歴").performClick()
            val interrupted = send()
            rule.waitUntil(10000) { app.hub.incoming.value?.peer?.alias == alias }
            val stale = app.hub.incoming.value!!
            rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            rule.waitUntil(5000) { interrupted.isCompleted }
            assertTrue(interrupted.isCancelled)
            assertNull(app.hub.incoming.value)
            rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            waitForRadios()
            val receiver = app.hub.connection(Route.LAN)
            val nearby = app.hub.connection(Route.NEARBY)
            val withdrawn = send()
            rule.waitUntil(10_000) { app.hub.incoming.value?.peer?.alias == alias }
            if (quickShare) rule.waitUntil(4_000) { app.hub.connection(Route.QUICK_SHARE) == null }
            val previousOffer = checkNotNull(app.hub.incoming.value)
            withdrawn.cancel()
            rule.waitUntil(5_000) { app.hub.incoming.value == null }
            waitForRadios()
            assertSame(receiver, app.hub.connection(Route.LAN))
            assertSame(nearby, app.hub.connection(Route.NEARBY))
            rule.runOnUiThread { app.accept(previousOffer) }
            assertNull(app.frame.value)
            val first = send()
            rule.waitUntil(10000) { app.hub.incoming.value?.peer?.alias == alias }
            if (quickShare) {
                rule.waitUntil(4_000) { app.hub.connection(Route.QUICK_SHARE) == null }
                rule.activityRule.scenario.recreate()
                rule.waitForIdle()
                assertFalse(app.hub.quickState.value.starting)
                assertNull(app.hub.connection(Route.QUICK_SHARE))
                assertSame(receiver, app.hub.connection(Route.LAN))
                assertSame(nearby, app.hub.connection(Route.NEARBY))
            }
            rule.runOnUiThread { app.accept(stale) }
            assertNull(app.frame.value)
            assertFalse(first.isCompleted)
            rule.onNodeWithText(alias).assertIsDisplayed()
            rule.onNodeWithText("拒否").performClick()
            rule.waitUntil(5000) { first.isCompleted }
            assertTrue(runCatching { runBlocking { first.await() } }.exceptionOrNull() is Rejected)
            assertNull(app.frame.value)
            waitForRadios()
            assertSame(receiver, app.hub.connection(Route.LAN))
            assertSame(nearby, app.hub.connection(Route.NEARBY))
            rule.onNodeWithText("転送").performClick()
            mode(Route.NEARBY).assertIsSelected()
            val scanner = app.hub.connection(Route.NEARBY) as NearbyTransport
            rule.waitUntil(8000) { scanner.scanning }
            val second = send()
            rule.waitUntil(10000) { app.hub.incoming.value?.peer?.alias == alias }
            rule.onNodeWithText(alias).assertIsDisplayed()
            rule.onNodeWithText("受信").performClick()
            assertTrue(approved.await(8, TimeUnit.SECONDS))
            assertEquals(Route.LAN, app.frame.value?.route)
            assertNull(app.hub.connection(Route.QUICK_SHARE))
            assertEquals(Route.NEARBY, app.prefs.options.value.route)
            val active = app.hub.connection(Route.LAN)!!
            rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            assertSame(active, app.hub.connection(Route.LAN))
            assertNull(app.hub.connection(Route.NEARBY))
            upload.countDown()
            runBlocking { withTimeout(8000) { second.await() } }
            rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            rule.waitUntil(20000) { app.frame.value?.phase?.ended == true }
            assertEquals(app.frame.value?.error, Phase.DONE, app.frame.value?.phase)
            val result = app.frame.value!!.saved.single()
            cleanup += result
            rule.waitUntil(12000) { app.hub.lanState.value.local != null && app.hub.connection(Route.LAN) !== active }
            waitForRadios()
            assertEquals(marker, app.contentResolver.openInputStream(result.uri)!!.reader().use { it.readText() })
            rule.onNodeWithText("閉じる").performScrollTo().performClick()
            rule.onNodeWithText(selected.name).performScrollTo().assertIsDisplayed()
            assertEquals(selected.uri, app.files.value.sources.single().uri)
            assertEquals(local.alias, app.hub.lanState.value.local?.alias)
        } finally {
            upload.countDown()
            scope.cancel()
            dir.deleteRecursively()
        }
    }
}
