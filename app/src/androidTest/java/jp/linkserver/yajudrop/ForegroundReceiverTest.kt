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
            app.prefs.update(previous.copy(automatic = false, route = Route.LAN, history = false, saveReceivedPng = true))
        }
        waitForBoth()
    }

    private fun waitForBoth() {
        rule.waitUntil(18000) {
            app.hub.lanState.value.local != null && app.hub.quickState.value.ready
        }
        assertTrue(app.hub.connection(Route.LAN) is LanTransport)
        assertTrue(app.hub.connection(Route.QUICK_SHARE) is RadioTransport)
    }

    // Discovered peers also have a transport subtitle. Match only the route selector.
    private fun mode(route: Route) = rule.onNode(hasText(app.getString(route.titleRes)) and isSelectable())

    private fun selectFile() {
        val test = File(app.cacheDir, "near-$nonce.txt").apply { writeText("Quick Share") }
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
        for (route in listOf(Route.LAN, Route.QUICK_SHARE)) {
            rule.onNode(hasText(app.getString(route.titleRes)) and hasContentDescription("受信待機中")).assertIsDisplayed()
        }
        val local = app.hub.lanState.value.local!!
        rule.onNodeWithText("${local.address}:${local.port}", substring = true).assertIsDisplayed()
        rule.onNodeWithText("閉じる").performClick()
        val listener = app.hub.connection(Route.LAN)!!
        val quick = app.hub.connection(Route.QUICK_SHARE)!!
        rule.onNodeWithText("変換").performClick()
        rule.onNodeWithText("履歴").performClick()
        rule.onNodeWithContentDescription("設定").performClick()
        rule.activityRule.scenario.recreate()
        rule.waitForIdle()
        assertSame(listener, app.hub.connection(Route.LAN))
        assertSame(quick, app.hub.connection(Route.QUICK_SHARE))
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertFalse(app.visible)
        assertNull(app.hub.connection(Route.LAN))
        assertNull(app.hub.connection(Route.QUICK_SHARE))
        assertNull(app.hub.lanState.value.local)
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        waitForBoth()
        assertNotSame(listener, app.hub.connection(Route.LAN))
        assertNotSame(quick, app.hub.connection(Route.QUICK_SHARE))
        rule.onNodeWithContentDescription("戻る").performClick()
        rule.onNodeWithText("転送").performClick()
        rule.onNodeWithText("受信待機中").assertIsDisplayed()
    }

    @Test fun automaticDiscoveryAndManualOverrideSurviveRecreation() {
        val quick = app.hub.connection(Route.QUICK_SHARE) as RadioTransport
        val lan = app.hub.connection(Route.LAN)
        fun toggle(expected: Boolean) {
            rule.onNodeWithContentDescription("設定").performClick()
            rule.onNodeWithText("送信方法を自動で選ぶ").performScrollTo().performClick()
            rule.waitUntil(4000) { app.prefs.options.value.automatic == expected }
            assertEquals(expected, Preferences(app).options.value.automatic)
            rule.onNodeWithContentDescription("戻る").performClick()
        }
        selectFile()
        mode(Route.LAN).assertIsSelected()
        toggle(true)
        rule.waitUntil(8000) { quick.scanning }
        rule.activityRule.scenario.recreate()
        rule.waitUntil(8000) { quick.scanning }
        Route.entries.forEach { mode(it).assertDoesNotExist() }
        rule.onNodeWithText("IPアドレスで接続").performScrollTo().assertIsDisplayed()
        toggle(false)
        mode(Route.LAN).assertIsSelected()
        rule.waitUntil(3000) { !quick.scanning }
        assertSame(lan, app.hub.connection(Route.LAN))
        assertSame(quick, app.hub.connection(Route.QUICK_SHARE))
    }

    @Test fun onlySendersChooseARouteAndBothReceiversStayOpen() {
        val lan = app.hub.connection(Route.LAN)!!
        val quick = app.hub.connection(Route.QUICK_SHARE) as RadioTransport
        mode(Route.LAN).assertDoesNotExist()
        mode(Route.QUICK_SHARE).assertDoesNotExist()
        assertFalse(quick.scanning)
        selectFile()
        mode(Route.LAN).assertIsSelected()
        mode(Route.QUICK_SHARE).performClick()
        rule.waitUntil(8000) { quick.scanning }
        rule.onNodeWithText("変換").performClick()
        rule.waitUntil(3000) { !quick.scanning }
        assertSame(quick, app.hub.connection(Route.QUICK_SHARE))
        rule.onNodeWithText("転送").performClick()
        rule.waitUntil(8000) { quick.scanning }
        mode(Route.LAN).performClick()
        rule.waitUntil(3000) { !quick.scanning }
        rule.onNodeWithText("IPアドレスで接続").performScrollTo().performClick()
        rule.onNode(hasSetTextAction()).performTextInput("999.0.0.1")
        rule.onNodeWithText("接続").performClick()
        rule.waitUntil(4000) { app.hub.lanState.value.warning != null }
        rule.onNodeWithContentDescription("端末を再検索").performScrollTo().performClick()
        rule.waitUntil(4000) { app.hub.lanState.value.warning == null }
        rule.onNodeWithContentDescription("選択を解除").performScrollTo().performClick()
        assertSame(lan, app.hub.connection(Route.LAN))
        assertSame(quick, app.hub.connection(Route.QUICK_SHARE))
        mode(Route.LAN).assertDoesNotExist()
        mode(Route.QUICK_SHARE).assertDoesNotExist()
        rule.onNodeWithText("受信待機中").assertIsDisplayed()
    }

    @Test fun oneUnavailableRouteDoesNotDisableTheOther() {
        val lan = app.hub.connection(Route.LAN)
        rule.runOnUiThread { app.hub.listen(setOf(Route.LAN), emptySet()) }
        assertSame(lan, app.hub.connection(Route.LAN))
        assertNull(app.hub.connection(Route.QUICK_SHARE))
        rule.onNodeWithText("LocalSendで受信待機中").assertIsDisplayed()
        rule.runOnUiThread { app.hub.listen(Route.entries.toSet(), emptySet()) }
        waitForBoth()
        val quick = app.hub.connection(Route.QUICK_SHARE)
        rule.runOnUiThread { app.hub.listen(setOf(Route.QUICK_SHARE), emptySet()) }
        assertNull(app.hub.connection(Route.LAN))
        assertSame(quick, app.hub.connection(Route.QUICK_SHARE))
        rule.onNodeWithText("Quick Shareで受信待機中").assertIsDisplayed()
    }

    @Test fun senderChoicePersistsAndBothListenersResume() {
        val hub = app.hub
        val lan = hub.connection(Route.LAN)
        selectFile()
        val quick = hub.connection(Route.QUICK_SHARE) as RadioTransport
        assertFalse(quick.scanning)
        mode(Route.QUICK_SHARE).performClick()
        rule.waitUntil(8_000) { quick.scanning }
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
        assertNotSame(quick, hub.connection(Route.QUICK_SHARE))
    }

    @Test fun rapidSwitchesPreserveBothListenersAndRenamingRefreshesBoth() {
        val originalLan = app.hub.connection(Route.LAN)
        val originalQuick = app.hub.connection(Route.QUICK_SHARE)
        selectFile()
        mode(Route.QUICK_SHARE).assertIsDisplayed()
        rule.mainClock.autoAdvance = false
        try {
            repeat(3) {
                mode(Route.QUICK_SHARE).performClick()
                rule.mainClock.advanceTimeBy(64)
                mode(Route.LAN).performClick()
                rule.mainClock.advanceTimeBy(64)
            }
        } finally {
            rule.mainClock.autoAdvance = true
        }
        waitForBoth()
        assertSame(originalLan, app.hub.connection(Route.LAN))
        assertSame(originalQuick, app.hub.connection(Route.QUICK_SHARE))
        mode(Route.LAN).assertIsSelected()
        rule.onNodeWithContentDescription("選択を解除").performScrollTo().performClick()
        val renamed = "Receiver-$nonce"
        rule.onNodeWithContentDescription("設定").performClick()
        rule.runOnUiThread { app.prefs.update(app.prefs.options.value.copy(alias = renamed)) }
        rule.waitUntil(12000) { app.hub.lanState.value.local?.alias == renamed }
        rule.onNodeWithContentDescription("戻る").performClick()
        waitForBoth()
        assertNotSame(originalLan, app.hub.connection(Route.LAN))
        assertNotSame(originalQuick, app.hub.connection(Route.QUICK_SHARE))
        rule.onNodeWithText(renamed).assertIsDisplayed()
        rule.onNodeWithText("受信待機中").assertIsDisplayed()
    }

    @Test fun receiveSettingNeverArchivesOutgoingPng() {
        assertTrue(app.prefs.options.value.saveReceivedPng)
        rule.onNodeWithContentDescription("設定").performClick()
        rule.onNodeWithText("受信した男優も保存").performScrollTo().assertIsDisplayed()
        rule.onNodeWithContentDescription("戻る").performClick()
        selectFile()
        val offer = CompletableDeferred<Incoming>()
        val local = checkNotNull(app.hub.lanState.value.local)
        val dir = File(app.cacheDir, "sender-$nonce").apply { check(mkdirs()) }
        try {
            LocalServer(androidIdentity(), "receiver", java.net.InetAddress.getByName(local.address), 0,
                {}, { it.peer.address == local.address && offer.complete(it) }, { offer.completeExceptionally(it) })
                .use { server ->
                    server.start()
                    rule.runOnUiThread { app.begin(Action.SEND, server.me) }
                    val wire = runBlocking(Dispatchers.IO) {
                        withTimeout(20_000) {
                            offer.await().receive(dir, object : TransferEvents {
                                override fun bytes(done: Long, total: Long, highBandwidth: Boolean?) {}
                                override fun preset(id: String) {}
                                override suspend fun confirm(alias: String, digits: String) = false
                            }).single()
                        }
                    }
                    rule.waitUntil(10000) { app.frame.value?.phase?.ended == true }
                    val result = checkNotNull(app.frame.value)
                    cleanup += result.encodedCopies
                    assertEquals(result.error, Phase.DONE, result.phase)
                    assertTrue(result.encodedCopies.isEmpty())
                    val restored = wire.file.inputStream().use { OpenYjtp.decode(it, File(dir, "restored")) }
                    assertEquals("Quick Share", restored.single().file.readText())
                    app.contentResolver.query(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        arrayOf("_id"), "relative_path=? AND _display_name=?",
                        arrayOf(downloadFolder(true), wire.entry.name), null)!!.use { assertEquals(0, it.count) }
                }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun rejectThenAcceptDuringOtherTasks() = exerciseLocalSend(recreate = false)

    @Test fun pendingLocalSendProtectsTheLinkUntilTheDecision() = exerciseLocalSend(recreate = true)

    private fun exerciseLocalSend(recreate: Boolean) {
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
            sender.send(app.hub.lanState.value.local!!, Outgoing(png, png.name), events)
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
            mode(Route.QUICK_SHARE).performClick()
            rule.onNodeWithText("履歴").performClick()
            val interrupted = send()
            rule.waitUntil(10000) { app.hub.incoming.value?.peer?.alias == alias }
            val stale = app.hub.incoming.value!!
            rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            rule.waitUntil(5000) { interrupted.isCompleted }
            assertTrue(interrupted.isCancelled)
            assertNull(app.hub.incoming.value)
            rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            waitForBoth()
            val receiver = app.hub.connection(Route.LAN)
            val withdrawn = send()
            rule.waitUntil(10_000) { app.hub.incoming.value?.peer?.alias == alias }
            rule.waitUntil(4_000) { app.hub.connection(Route.QUICK_SHARE) == null }
            val previousOffer = checkNotNull(app.hub.incoming.value)
            withdrawn.cancel()
            rule.waitUntil(5_000) { app.hub.incoming.value == null }
            waitForBoth()
            assertSame(receiver, app.hub.connection(Route.LAN))
            rule.runOnUiThread { app.accept(previousOffer) }
            assertNull(app.frame.value)
            val first = send()
            rule.waitUntil(10000) { app.hub.incoming.value?.peer?.alias == alias }
            if (recreate) {
                rule.waitUntil(4_000) { app.hub.connection(Route.QUICK_SHARE) == null }
                rule.activityRule.scenario.recreate()
                rule.waitForIdle()
                assertFalse(app.hub.quickState.value.starting)
                assertNull(app.hub.connection(Route.QUICK_SHARE))
                assertSame(receiver, app.hub.connection(Route.LAN))
            }
            rule.runOnUiThread { app.accept(stale) }
            assertNull(app.frame.value)
            assertFalse(first.isCompleted)
            rule.onNodeWithText(alias).assertIsDisplayed()
            rule.onNodeWithText("拒否").performClick()
            rule.waitUntil(5000) { first.isCompleted }
            assertTrue(runCatching { runBlocking { first.await() } }.exceptionOrNull() is Rejected)
            assertNull(app.frame.value)
            waitForBoth()
            assertSame(receiver, app.hub.connection(Route.LAN))
            rule.onNodeWithText("転送").performClick()
            mode(Route.QUICK_SHARE).assertIsSelected()
            val scanner = app.hub.connection(Route.QUICK_SHARE) as RadioTransport
            rule.waitUntil(8000) { scanner.scanning }
            val second = send()
            rule.waitUntil(10000) { app.hub.incoming.value?.peer?.alias == alias }
            rule.onNodeWithText(alias).assertIsDisplayed()
            rule.onNodeWithText("受信").performClick()
            assertTrue(approved.await(8, TimeUnit.SECONDS))
            assertEquals(Route.LAN, app.frame.value?.route)
            assertNull(app.hub.connection(Route.QUICK_SHARE))
            assertEquals(Route.QUICK_SHARE, app.prefs.options.value.route)
            val active = app.hub.connection(Route.LAN)!!
            rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            assertSame(active, app.hub.connection(Route.LAN))
            assertNull(app.hub.connection(Route.QUICK_SHARE))
            upload.countDown()
            runBlocking { withTimeout(8000) { second.await() } }
            rule.waitUntil(20000) { app.frame.value?.phase?.ended == true }
            val frame = checkNotNull(app.frame.value)
            cleanup += frame.saved + frame.encodedCopies
            assertEquals(frame.error, Phase.DONE, frame.phase)
            val result = frame.saved.single()
            val archive = frame.encodedCopies.single()
            assertEquals(png.name, archive.name)
            assertArrayEquals(png.readBytes(), app.contentResolver.openInputStream(archive.uri)!!.use { it.readBytes() })
            val manager = app.getSystemService(android.app.NotificationManager::class.java)
            if (manager.areNotificationsEnabled()) {
                rule.waitUntil(5000) { manager.activeNotifications.any { it.id == TransferService.RESULT_ID } }
                val notice = manager.activeNotifications.single { it.id == TransferService.RESULT_ID }.notification
                val open = notice.actions.single { it.title == app.getString(R.string.open_file) }
                assertTrue(open.actionIntent.isActivity)
                assertEquals(result.uri, result.viewIntent().data)
            }
            rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            rule.waitUntil(12000) { app.hub.lanState.value.local != null && app.hub.connection(Route.LAN) !== active }
            waitForBoth()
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
