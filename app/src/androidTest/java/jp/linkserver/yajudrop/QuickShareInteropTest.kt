package jp.linkserver.yajudrop

import android.app.ActivityManager
import android.app.Notification
import android.app.PendingIntent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Process
import android.provider.MediaStore
import android.util.Base64
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.yajudrop.data.*
import jp.linkserver.yajudrop.session.*
import jp.linkserver.yajudrop.transfer.RadioTransport
import jp.linkserver.yajudrop.transfer.Route
import jp.linkserver.yajudrop.transfer.quickshare.QuickShareTransport
import jp.linkserver.yajudrop.transfer.quickshare.googleAvailable
import jp.linkserver.yajudrop.transfer.quickshare.independent.IndependentTransport
import jp.linkserver.yajudrop.transfer.lan.LocalClient
import jp.linkserver.yajudrop.transfer.lan.androidIdentity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/**
 * Opt-in two-device tests. The operators must compare both PINs and approve on screen.
 * The other device can run the stock Quick Share UI without this APK. The same scenario
 * also checks coexistence with another YajuDrop installation using either existing route.
 */
@RunWith(AndroidJUnit4::class)
class QuickShareInteropTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private val args get() = InstrumentationRegistry.getArguments()
    private val app by lazy { rule.activity.application as YajuDrop }

    private fun status(message: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("quick", message) })
    }

    private fun targetName(): String? = args.getString("quickPeer") ?: args.getString("quickPeer64")?.let {
        Base64.decode(it, Base64.URL_SAFE or Base64.NO_WRAP).decodeToString()
    }

    /** Isolate Quick Share startup on AOSP images without a second radio listener. */
    @Test fun independentWithoutPlayServices() {
        if (args.getString("noGms") != "true") return
        assertTrue(app.packageManager.getLaunchIntentForPackage("com.google.android.gms") == null &&
            runCatching { app.packageManager.getApplicationInfo("com.google.android.gms", 0) }
                .exceptionOrNull() is android.content.pm.PackageManager.NameNotFoundException)
        val original = app.prefs.options.value
        try {
            rule.runOnUiThread { app.prefs.update(original.copy(quickBackendForTest = QuickBackend.AUTO)) }
            rule.waitUntil(35000) {
                app.hub.quickState.value.ready && app.hub.connection(Route.QUICK_SHARE) is IndependentTransport
            }
        } finally {
            rule.runOnUiThread { app.prefs.update(original) }
        }
    }

    /** Automatic selection prefers the independent backend even on a GMS phone. */
    @Test fun automaticBackendAndSwitch() {
        val expected = args.getString("expectBackend") ?: return
        val original = app.prefs.options.value
        val hub = app.hub
        val google = googleAvailable(app)
        fun select(choice: QuickBackend) {
            rule.runOnUiThread { app.prefs.update(original.copy(quickBackendForTest = choice)) }
            rule.waitUntil(35000) {
                val radio = hub.connection(Route.QUICK_SHARE)
                when (choice) {
                    QuickBackend.AUTO -> hub.quickState.value.ready &&
                        if (expected == QuickBackend.GOOGLE.name) radio is QuickShareTransport else radio is IndependentTransport
                    QuickBackend.GOOGLE -> if (google) radio is QuickShareTransport
                        else radio == null && hub.quickState.value.warning != null
                    QuickBackend.INDEPENDENT -> radio is IndependentTransport
                }
            }
            assertEquals(QuickBackend.AUTO, Preferences(app).options.value.quickBackendForTest)
        }
        try {
            select(QuickBackend.AUTO)
            // Nearby starts concurrently with Quick Share on a cold launch.
            rule.waitUntil(35000) { hub.nearbyState.value.ready }
            val other = checkNotNull(hub.connection(Route.NEARBY))
            select(QuickBackend.INDEPENDENT)
            select(QuickBackend.GOOGLE)
            select(QuickBackend.AUTO)
            assertSame(other, hub.connection(Route.NEARBY))
        } finally {
            rule.runOnUiThread { app.prefs.update(original) }
        }
    }

    @Test fun clipboardToStockQuickShare() {
        val name = targetName() ?: return
        val options = app.prefs.options.value
        try {
            rule.runOnUiThread {
                app.prefs.update(options.copy(plainExternal = true, automatic = false, route = Route.QUICK_SHARE))
                app.paste(android.content.ClipData.newPlainText(null, "YajuDrop テスト 123"))
            }
            fun target() = app.hub.quickState.value.peers.singleOrNull { !it.yaju && it.alias == name }
            rule.waitUntil(35000) { target() != null && app.files.value.preview != null }
            rule.runOnUiThread { app.begin(Action.SEND, checkNotNull(target())) }
            rule.waitUntil(120000) { app.frame.value?.phase?.ended == true }
            assertEquals(app.frame.value?.error, Phase.DONE, app.frame.value?.phase)
            assertNull(app.frame.value?.cover)
        } finally {
            rule.runOnUiThread { app.cancel(); app.dismiss(); app.clearSelection(); app.prefs.update(options) }
        }
    }

    /** Keep the other device's receive screen open. This test never sends a connection request. */
    @Test fun rediscoverStockPeer() {
        val partner = targetName()
        Assume.assumeTrue(!partner.isNullOrBlank())
        val rounds = args.getString("scanRounds", "0").toInt()
        Assume.assumeTrue(rounds != 0)
        require(rounds in 1..12)
        withSelectedFile { hub, radio ->
            val misses = mutableListOf<Int>()
            for (round in 1..rounds) {
                val start = android.os.SystemClock.elapsedRealtime()
                rule.onNode(hasText(app.getString(Route.QUICK_SHARE.titleRes)) and isSelectable()).performClick()
                rule.waitUntil(30_000) {
                    hub.quickState.value.peers.any { it.alias == partner } ||
                        android.os.SystemClock.elapsedRealtime() - start >= 25_000
                }
                val elapsed = android.os.SystemClock.elapsedRealtime() - start
                val found = hub.quickState.value.peers.any { it.alias == partner }
                if (!found) misses += round
                if (round == rounds && found) args.getString("holdMs")?.let { value ->
                    val duration = value.toLong().also { require(it in 1..120_000) }
                    val until = android.os.SystemClock.elapsedRealtime() + duration
                    var missingSince: Long? = null
                    rule.waitUntil(duration + 5000) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (hub.quickState.value.peers.any { it.alias == partner }) missingSince = null
                        else if (missingSince == null) missingSince = now
                        assertTrue("Peer disappeared while visible", now - (missingSince ?: now) < 3000)
                        now >= until
                    }
                    status("visible for ${duration}ms")
                }
                status("scan $round found=$found in ${elapsed}ms")
                assertTrue(hub.quickState.value.peers.all { it.route == Route.QUICK_SHARE })
                rule.onNode(hasText(app.getString(Route.LAN.titleRes)) and isSelectable()).performClick()
                rule.waitUntil(5_000) { !radio.scanning && hub.quickState.value.peers.isEmpty() }
                assertSame(radio, hub.connection(Route.QUICK_SHARE))
                assertTrue(hub.quickState.value.ready)
            }
            assertTrue("Discovery missed attempts $misses", misses.isEmpty())
        }
    }

    /** Run on Android 10–12L with location refused permanently and Wi-Fi connected. */
    @Test fun deniedLocationKeepsLocalSend() {
        Assume.assumeTrue(args.getString("deniedLocation") == "true")
        val hub = app.hub
        val original = app.prefs.options.value
        try {
            rule.waitUntil(15_000) { hub.lanState.value.ready }
            val lan = checkNotNull(hub.connection(Route.LAN))
            val explanation = hasText("周囲の端末を検出", substring = true) and
                hasText("現在地は取得しません", substring = true)
            rule.onNode(explanation).assertIsDisplayed()
            rule.onNodeWithContentDescription("設定").performClick()
            rule.onNode(explanation).performScrollTo().assertIsDisplayed()
            rule.onNodeWithText("設定を開く").assertHasClickAction()
            rule.onNodeWithContentDescription("戻る").performClick()
            rule.onNode(explanation).assertIsDisplayed()
            rule.onNodeWithText("LocalSendで受信待機中").assertIsDisplayed()
            assertSame(lan, hub.connection(Route.LAN))
            assertNull(hub.connection(Route.QUICK_SHARE))
        } finally {
            rule.runOnUiThread { app.prefs.update(original) }
        }
    }

    /** Start with Bluetooth off and Wi-Fi connected. Only the operator may enable Bluetooth. */
    @Test fun disabledBluetoothKeepsLocalSend() {
        Assume.assumeTrue(args.getString("bluetoothOff") == "true")
        val hub = app.hub
        val original = app.prefs.options.value
        try {
            rule.waitUntil(20_000) { hub.lanState.value.ready }
            val lan = checkNotNull(hub.connection(Route.LAN))
            rule.onNodeWithContentDescription("設定").performClick()
            rule.onNodeWithText("Bluetoothをオンにする").performScrollTo().assertHasClickAction()
            rule.onNodeWithContentDescription("戻る").performClick()
            rule.onNodeWithText("Quick ShareにはBluetoothが必要です").assertIsDisplayed()
            rule.onNodeWithContentDescription("端末情報").performClick()
            rule.onNodeWithText("Quick Share　Bluetoothがオフです").assertIsDisplayed()
            rule.onNodeWithText("再接続").assertDoesNotExist()
            rule.onNodeWithText("閉じる").performClick()
            assertSame(lan, hub.connection(Route.LAN))
            assertNull(hub.connection(Route.QUICK_SHARE))
            status("Bluetooth suspended")
            if (args.getString("restoreBluetooth") == "true") {
                rule.onNodeWithText("Bluetoothをオンにする").performClick()
                status("Bluetooth dialog")
                rule.waitUntil(45_000) {
                    hub.quickState.value.ready && hub.lanState.value.ready
                }
                rule.onNodeWithText("Bluetoothをオンにする").assertDoesNotExist()
                status("Bluetooth restored")
            }
        } finally {
            rule.runOnUiThread { app.prefs.update(original) }
        }
    }

    @Test fun mobileDataDoesNotStartLanDiscovery() {
        Assume.assumeTrue(args.getString("cellularOnly") == "true")
        val manager = app.getSystemService(ConnectivityManager::class.java)
        val network = checkNotNull(manager.activeNetwork)
        val caps = checkNotNull(manager.getNetworkCapabilities(network))
        assertTrue(caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
        assertFalse(caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
        assertFalse(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
        val addresses = checkNotNull(manager.getLinkProperties(network)).linkAddresses
        status("private carrier IPv4 " + addresses.any {
            it.address is java.net.Inet4Address && it.address.isSiteLocalAddress
        })
        withSelectedFile { hub, radio ->
            rule.onNodeWithText("Wi-Fiに接続してください").assertIsDisplayed()
            rule.onNodeWithContentDescription("端末を再検索").assertDoesNotExist()
            rule.onNodeWithText("IPアドレスで接続").assertDoesNotExist()
            rule.onNode(hasText(app.getString(Route.QUICK_SHARE.titleRes)) and isSelectable()).performClick()
            rule.waitUntil(5_000) { radio.scanning }
            assertEquals(network, manager.activeNetwork)
            assertNull(hub.connection(Route.LAN))
            assertNull(hub.lanState.value.local)
            assertTrue(hub.quickState.value.ready)
            rule.onNodeWithText("Wi-Fiに接続してください").assertDoesNotExist()
            rule.onNodeWithContentDescription("端末を再検索").performScrollTo().assertIsDisplayed()
        }
    }

    /** Operator toggles the test device's Wi-Fi off and on while Quick Share searches. */
    @Test fun wifiHandoverRetainsRadioListeners() {
        Assume.assumeTrue(args.getString("switchWifi") == "true")
        withSelectedFile { hub, radio ->
            rule.onNode(hasText(app.getString(Route.QUICK_SHARE.titleRes)) and isSelectable()).performClick()
            rule.waitUntil(20_000) { radio.scanning && hub.lanState.value.ready }
            val lan = checkNotNull(hub.connection(Route.LAN))
            fun verifyRadios() {
                assertSame(radio, hub.connection(Route.QUICK_SHARE))
                assertTrue(radio.scanning)
                assertTrue(hub.quickState.value.ready)
            }
            status("disconnect Wi-Fi")
            rule.waitUntil(45_000) { hub.lanState.value.warning != null && !hub.lanState.value.ready }
            assertNull(hub.connection(Route.LAN))
            assertTrue(hub.lanState.value.peers.isEmpty())
            verifyRadios()
            status("restore Wi-Fi")
            rule.waitUntil(60_000) { hub.lanState.value.ready }
            assertNotSame(lan, hub.connection(Route.LAN))
            assertNotNull(hub.lanState.value.local)
            verifyRadios()
            status("Wi-Fi restored")
        }
    }

    /** Pair with QuickShareBeaconTest on the other phone. No connection request is sent. */
    @Test fun signalFromSendScreen() {
        Assume.assumeTrue(args.getString("sendBeacon") == "true")
        withSelectedFile { hub, radio ->
            assertFalse(radio.scanning)
            rule.onNode(hasText(app.getString(Route.QUICK_SHARE.titleRes)) and isSelectable()).performClick()
            rule.waitUntil(5_000) { radio.scanning }
            status("searching")
            // Keep the actual search screen visible for a separate phone to sample BLE.
            android.os.SystemClock.sleep(5_000)
            rule.onNode(hasText(app.getString(Route.LAN.titleRes)) and isSelectable()).performClick()
            rule.waitUntil(5_000) { !radio.scanning && hub.quickState.value.peers.isEmpty() }
            status("stopped")
        }
    }

    // Opt-in fault injection. Only the test app's own private, secondary process is eligible.
    private fun stopTestRadio() {
        val processes = app.getSystemService(ActivityManager::class.java).runningAppProcesses
        val radio = checkNotNull(processes.singleOrNull {
            it.uid == Process.myUid() && it.pid != Process.myPid() &&
                it.processName == "${app.packageName}:quickshare"
        })
        Process.killProcess(radio.pid)
    }

    @Test fun recoverIdleRadio() {
        Assume.assumeTrue(args.getString("restartQuick") == "true")
        withSelectedFile { hub, radio ->
            val lan = hub.connection(Route.LAN)
            rule.onNode(hasText(app.getString(Route.QUICK_SHARE.titleRes)) and isSelectable()).performClick()
            rule.waitUntil(8_000) { radio.scanning }
            stopTestRadio()
            rule.waitUntil(8_000) { hub.connection(Route.QUICK_SHARE) !== radio }
            assertFalse(radio.scanning)
            assertNull(hub.incoming.value)
            rule.waitUntil(25_000) {
                hub.quickState.value.ready &&
                    (hub.connection(Route.QUICK_SHARE) as? RadioTransport)?.scanning == true
            }
            assertSame(lan, hub.connection(Route.LAN))
            assertNull(app.frame.value)
            if (args.getString("repeatFailure") == "true") {
                stopTestRadio()
                rule.waitUntil(8_000) { hub.quickState.value.warning != null }
                assertNull(hub.connection(Route.QUICK_SHARE))
                rule.onNodeWithContentDescription("端末を再検索").performScrollTo().performClick()
                rule.waitUntil(25_000) { hub.quickState.value.ready }
                assertSame(lan, hub.connection(Route.LAN))
            }
        }
    }

    private fun withSelectedFile(check: (NetworkHub, RadioTransport) -> Unit) {
        val options = app.prefs.options.value
        val hub = app.hub
        val input = File.createTempFile("discovery", ".txt", app.cacheDir)
        var fixture: Saved? = null
        try {
            input.writeText("Quick Share")
            val file = Storage(app).save(listOf(Output(input, input.name, "text/plain", false)), { _, _ -> }, {}).single()
            fixture = file
            rule.runOnUiThread {
                app.prefs.update(options.copy(alias = "YajuDrop-QA", automatic = false, route = Route.LAN,
                    quickBackendForTest = if (args.getString("restartQuick") == "true") QuickBackend.GOOGLE
                        else args.getString("quickBackend")?.let(QuickBackend::valueOf) ?: options.quickBackendForTest))
                app.select(listOf(file.uri))
            }
            rule.waitUntil(30_000) { app.files.value.preview != null &&
                hub.quickState.value.ready }
            val radio = hub.connection(Route.QUICK_SHARE) as RadioTransport
            when (args.getString("quickBackend")) {
                "GOOGLE" -> assertTrue(radio is QuickShareTransport)
                "INDEPENDENT" -> assertTrue(radio is IndependentTransport)
            }
            check(hub, radio)
        } finally {
            rule.runOnUiThread {
                app.hub.dismiss()
                app.clearSelection()
                app.prefs.update(options)
            }
            fixture?.let { app.contentResolver.delete(it.uri, null, null) }
            input.delete()
        }
    }

    /** Count only our receive directory, including rows still hidden during publication. */
    @Suppress("DEPRECATION")
    private fun receivedRows(): Set<Long> {
        val downloads = MediaStore.setIncludePending(MediaStore.Downloads.EXTERNAL_CONTENT_URI)
        val folders = arrayOf(downloadFolder(false), downloadFolder(true))
        return checkNotNull(app.contentResolver.query(downloads, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH} IN (?,?)", folders, null)).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getLong(0)) }
        }
    }

    /** Pick the exact PNG saved by the stock receiver through Android's document picker. */
    @Test fun restoreStockDownload() {
        val requested = args.getString("stockPng")
        Assume.assumeNotNull(requested)
        require(requested!!.matches(Regex("YajuDrop-[a-f0-9]{8}\\.png")))
        val wireSize = requireNotNull(args.getString("wireSize")).toLong()
        val sizes = fixtureSizes()
        val options = app.prefs.options.value
        val before = receivedRows()
        var restoring = false
        try {
            app.prefs.update(options.copy(history = false))
            rule.onNodeWithText("変換").performClick()
            rule.onNodeWithText("元に戻す").performClick()
            rule.onNodeWithText("PNGを選ぶ").performScrollTo().performClick()
            status("choose stock download")
            rule.waitUntil(90_000) { app.files.value.sources.isNotEmpty() }
            val source = app.files.value.sources.single()
            assertEquals(requested, source.name)
            assertEquals(wireSize, source.size)
            rule.waitUntil(20_000) { app.files.value.preview != null }
            val preset = Preset.valueOf(args.getString("expectedCover", "MUR"))
            val bounds = rule.onNodeWithContentDescription("プレビュー").fetchSemanticsNode().size
            assertEquals(preset.aspectRatio * bounds.height, bounds.width.toFloat(), 1f)
            restoring = true
            rule.onNodeWithText("復元して保存").performScrollTo().performClick()
            status("restoring stock download")
            val result = waitForResult(args.getString("transferTimeoutMs")?.toLong() ?: 300_000L)
            assertEquals(result.error, Phase.DONE, result.phase)
            assertEquals(Action.EXTRACT, result.action)
            assertTrue("Unexpected cover", preset.image(app).sameAs(result.cover))
            verifyRestored(result, sizes)
        } finally {
            val outputs = rule.runOnUiThread {
                val frame = app.frame.value
                app.cancel()
                app.dismiss()
                app.clearSelection()
                app.prefs.update(options)
                if (restoring && frame?.action == Action.EXTRACT) frame.saved else emptyList()
            }
            outputs.forEach { app.contentResolver.delete(it.uri, null, null) }
        }
        assertEquals(before, receivedRows())
    }

    private fun fixtureSizes(): List<Long> {
        val sizes = args.getString("sizes")?.split(',')?.map(String::toLong)
            ?: args.getString("blocks", "32").split(',').map { it.toInt() * 65536L }
        val testLimit = 8L shl 30
        require(sizes.size in 1..256 && sizes.all { it in 0..testLimit })
        require(sizes.sum() <= testLimit)
        return sizes
    }

    private fun waitForResult(timeout: Long): Frame {
        rule.waitUntil(timeout) {
            // Avoid driving Compose's test clock continuously while only the service is visible.
            if (!app.visible) runBlocking {
                withTimeoutOrNull(750) { app.frame.first { it?.phase?.ended == true } }
            }
            app.frame.value?.phase?.ended == true
        }
        return checkNotNull(app.frame.value)
    }

    private fun verifyRestored(result: Frame, sizes: List<Long>) {
        assertEquals(sizes.size, result.saved.size)
        assertEquals(sizes.size, result.saved.map { it.uri }.distinct().size)
        val storage = Storage(app)
        val publishedNames = mutableSetOf<String>()
        val remaining = sizes.toMutableList()
        val pattern = ByteArray(65536) { it.toByte() }
        val buffer = ByteArray(65536)
        for ((index, output) in result.saved.withIndex()) {
            val published = storage.source(output.uri)
            assertTrue("Saved names must be unique", publishedNames.add(published.name.lowercase()))
            assertTrue("The displayed file name differs from the published one", published.name == output.name)
            if (args.getString("namedBundle") == "true") {
                assertTrue(output.name.endsWith("-資料 ${index + 1}.bin"))
            }
            val digest = MessageDigest.getInstance("SHA-256")
            val crc = java.util.zip.CRC32()
            var length = 0L
            app.contentResolver.openInputStream(output.uri)!!.use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                    crc.update(buffer, 0, n)
                    length += n
                }
            }
            if (args.getString("namedBundle") == "true") assertEquals(sizes[index], length)
            published.size?.let { assertEquals(it, length) }
            assertTrue("Unexpected file length $length", remaining.remove(length))
            val expectedDigest = MessageDigest.getInstance("SHA-256")
            val expectedCrc = java.util.zip.CRC32()
            repeat((length / pattern.size).toInt()) {
                expectedDigest.update(pattern)
                expectedCrc.update(pattern)
            }
            expectedDigest.update(pattern, 0, (length % pattern.size).toInt())
            expectedCrc.update(pattern, 0, (length % pattern.size).toInt())
            assertEquals(expectedCrc.value, crc.value)
            assertArrayEquals(expectedDigest.digest(), digest.digest())
        }
        status("digest verified for ${sizes.size} file(s)")
    }

    private fun exercise(send: Boolean) {
        val partner = targetName()
        Assume.assumeTrue(!partner.isNullOrBlank())
        val automatic = args.getString("automatic") == "true"
        val racing = automatic && args.getString("race") == "true"
        var route = Route.valueOf(args.getString("transport", "QUICK_SHARE"))
        val alias = args.getString("localAlias", "YajuDrop-QA")
        val hub = app.hub
        val selected = when (route) {
            Route.QUICK_SHARE -> hub.quickState
            Route.MTA -> hub.mtaState
            Route.NEARBY -> hub.nearbyState
            Route.LAN -> hub.lanState
        }
        val options = app.prefs.options.value
        val generated = File(app.cacheDir, "YajuDrop-QS-" + UUID.randomUUID())
        val saved = mutableListOf<Saved>()
        var verifiedOffer = false
        val sizes = fixtureSizes()
        val expected = args.getString("expect", "done")
        val timeout = args.getString("transferTimeoutMs")?.toLong() ?: 300_000L
        require(expected in setOf("done", "cancel", "reject", "disconnect", "timeout", "damaged"))
        require(!send || expected != "damaged")
        val plain = args.getString("ordinary") == "true"
        val reconnect = args.getString("reconnect") == "true"
        if (reconnect) require(send && !automatic && route == Route.QUICK_SHARE && expected in listOf("cancel", "disconnect"))
        val cancelAt = args.getString("cancelAt")?.toInt()
        if (cancelAt != null) require(expected == "cancel" && cancelAt in 1..90)
        val cancelDuring = args.getString("cancelDuring")?.let(Phase::valueOf)
        if (cancelDuring != null) {
            require(!send && expected == "cancel" && !args.containsKey("notificationAt"))
            require(cancelDuring in setOf(Phase.READ, Phase.VERIFY, Phase.EXPAND, Phase.DECODE, Phase.SAVE))
        }
        val beforeRows = if (cancelDuring != null) receivedRows() else null
        var cancelledDuring: Phase? = null
        val samples = TransferSamples()
        val reportPhases = args.getString("reportPhases") == "true"
        val observer = app.scope.launch {
            var previous: Phase? = null
            var high: Boolean? = null
            var lastDecile = -1
            var firstByteAt = 0L
            var measured = false
            var cpu = 0L
            var allocated = 0L
            var gc = 0L
            fun runtime(name: String) = android.os.Debug.getRuntimeStat("art.gc.$name")?.toLongOrNull() ?: 0L
            app.frame.collect { frame ->
                if (frame != null && (frame.route == route || racing)) {
                    if (frame.phase == Phase.PREPARE && previous != Phase.PREPARE) {
                        firstByteAt = 0
                        lastDecile = -1
                        measured = false
                    }
                    samples.see(frame)
                    if (cancelAt != null && cancelledDuring == null && frame.phase == Phase.TRANSFER &&
                        frame.percent >= cancelAt && frame.bytes < frame.total) {
                        cancelledDuring = frame.phase
                        status("cancel at ${frame.bytes}/${frame.total}")
                        app.cancel()
                    }
                    if (frame.phase == cancelDuring && cancelledDuring == null &&
                        frame.bytes > 0 && frame.bytes < frame.total && !frame.finished) {
                        cancelledDuring = frame.phase
                        app.cancel()
                        status("cancel during ${frame.phase} at ${frame.bytes}/${frame.total}")
                    }
                    if (reportPhases && previous != frame.phase) {
                        status("phase ${frame.phase.name} at ${android.os.SystemClock.elapsedRealtime()}")
                        // Only the app process. GMS and its worker process are not included.
                        if (frame.phase == Phase.TRANSFER) {
                            cpu = android.os.Process.getElapsedCpuTime()
                            allocated = runtime("bytes-allocated")
                            gc = runtime("gc-count")
                        } else if (previous == Phase.TRANSFER) {
                            status("main cpuMs=${android.os.Process.getElapsedCpuTime() - cpu} " +
                                "artAllocatedDeltaKiB=${(runtime("bytes-allocated") - allocated) / 1024} " +
                                "gc=${runtime("gc-count") - gc}")
                        }
                        previous = frame.phase
                    }
                    if (reportPhases && frame.phase == Phase.TRANSFER && frame.bytes > 0 && !measured) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (firstByteAt == 0L) firstByteAt = now
                        if (frame.bytes == frame.total) {
                            status("first to last byte sample ${now - firstByteAt}ms")
                            measured = true
                        }
                    }
                    if (reportPhases && frame.phase == Phase.TRANSFER && frame.highBandwidth != high) {
                        high = frame.highBandwidth
                        status("high bandwidth $high at ${frame.bytes} bytes")
                    }
                    if (reportPhases && frame.phase == Phase.TRANSFER && frame.total >= (1L shl 30) &&
                        frame.percent / 10 > lastDecile) {
                        lastDecile = frame.percent / 10
                        status("radio ${frame.percent}% ${frame.bytes}/${frame.total} at ${android.os.SystemClock.elapsedRealtime()}")
                    }
                }
            }
        }
        try {
            rule.runOnUiThread {
                app.prefs.update(options.copy(alias = alias, automatic = automatic, route = Route.LAN,
                    plainExternal = plain,
                    quickBackendForTest = args.getString("quickBackend")?.let(QuickBackend::valueOf) ?: options.quickBackendForTest,
                    preset = args.getString("preset")?.let(Preset::valueOf) ?: Preset.MUR,
                    history = false, saveReceivedPng = false))
            }
            rule.waitForIdle()
            rule.waitUntil(30_000) {
                selected.value.ready && hub.quickState.value.ready &&
                    (route != Route.LAN || hub.lanState.value.local?.alias == alias)
            }
            args.getString("quickBackend")?.let { backend ->
                if (backend != QuickBackend.AUTO.name) {
                    assertEquals(backend == QuickBackend.INDEPENDENT.name, hub.connection(Route.QUICK_SHARE)
                        is IndependentTransport)
                }
            }
            val originalLan = if (args.getString("checkLanRecovery") == "true") {
                rule.waitUntil(15_000) { hub.lanState.value.ready && hub.lanState.value.local?.alias == alias }
                checkNotNull(hub.lanState.value.local)
            } else null
            if (args.getString("waitForSplit") == "true") {
                status("open split")
                rule.waitUntil(70_000) { rule.activity.isInMultiWindowMode && app.visible && selected.value.ready }
            }
            status("ready")
            if (route == Route.LAN) {
                status("local ID " + checkNotNull(selected.value.local).fingerprint.take(12))
            }
            if (send) {
                // Large synthetic inputs can take minutes to generate on a real device.
                // Allow both screens to leave discovery until the fixtures are ready.
                val prepareInBackground = args.getString("prepareInBackground") == "true"
                if (prepareInBackground) {
                    val activity = rule.activity
                    rule.runOnUiThread { assertTrue(activity.moveTaskToBack(true)) }
                    rule.waitUntil(5_000) { !app.visible }
                    status("generating inputs")
                }
                val buffer = ByteArray(65536) { it.toByte() }
                check(generated.mkdir())
                val inputs = sizes.mapIndexed { i, size ->
                    val part = File(generated, i.toString())
                    part.outputStream().use { output ->
                        repeat((size / buffer.size).toInt()) { output.write(buffer) }
                        output.write(buffer, 0, (size % buffer.size).toInt())
                    }
                    val suffix = if (sizes.size == 1) "" else "-資料 ${i + 1}"
                    Output(part, "${generated.name}$suffix.bin", BINARY, false)
                }
                saved += Storage(app).save(inputs, { _, _ -> }, {})
                inputs.forEach { it.file.delete() }
                if (prepareInBackground) {
                    status("inputs ready")
                    rule.waitUntil(60_000) { app.visible && selected.value.ready }
                }
                if (plain) status("fixture ${generated.name}")
                rule.runOnUiThread { app.select(saved.map { it.uri }) }
                rule.waitUntil(12000) { app.files.value.preview != null }
                val scanStart = android.os.SystemClock.elapsedRealtime()
                if (automatic) {
                    Route.entries.forEach { rule.onNode(hasText(app.getString(it.titleRes)) and isSelectable()).assertDoesNotExist() }
                    rule.waitUntil(15_000) { (hub.connection(Route.QUICK_SHARE) as? RadioTransport)?.scanning == true }
                } else {
                    // The route selector can enter composition after the preview is ready.
                    val selector = hasText(app.getString(route.titleRes)) and isSelectable()
                    rule.waitUntil(12_000) { rule.onAllNodes(selector).fetchSemanticsNodes().size == 1 }
                    rule.onNode(selector).performClick()
                    rule.onNode(hasText(app.getString(route.titleRes)) and isSelected()).assertIsDisplayed()
                }
                rule.waitUntil(50_000) {
                    selected.value.peers.any { it.alias == partner &&
                        (args.getString("expectDirect") != "true" || it.direct) }
                }
                if (automatic && args.getString("expectBoth") == "true") {
                    rule.waitUntil(30_000) {
                        hub.nearbyState.value.peers.any { it.alias == partner && it.direct } &&
                            hub.lanState.value.peers.any { it.alias == partner && it.yaju }
                    }
                    rule.onAllNodesWithText(partner!!).assertCountEquals(1)
                    status("merged")
                }
                status("discovered in ${android.os.SystemClock.elapsedRealtime() - scanStart}ms")
                if (args.getString("discoveryOnly") == "true") return
                // Exercise the same list item after one or more advertising refreshes.
                args.getString("discoveryDelayMs")?.let {
                    Thread.sleep(it.toLong().also { delay -> require(delay in 0..60_000L) })
                }
                val peer = selected.value.peers.single { it.alias == partner }
                assertEquals(route, peer.route)
                args.getString("expectDirect")?.let {
                    assertEquals(it.toBooleanStrict(), peer.direct)
                    status("direct sender " + peer.direct)
                }
                args.getString("expectYaju")?.let {
                    assertEquals(it.toBooleanStrict(), peer.yaju)
                    rule.onNode(hasText(peer.alias) and hasText(app.getString(peer.labelRes)))
                        .performScrollTo().assertIsDisplayed()
                }
                if (route == Route.LAN) {
                    rule.onNode(hasText(peer.alias) and hasText(app.getString(peer.labelRes)))
                        .performScrollTo().assertIsDisplayed()
                    rule.onNodeWithText(peer.address, substring = true).assertDoesNotExist()
                }
                rule.onNodeWithText(peer.alias).performScrollTo().performClick()
                if (route == Route.LAN) {
                    status("compare ID " + peer.fingerprint.take(12))
                    if (racing) {
                        rule.waitUntil(timeout) {
                            app.frame.value?.pairingCode != null || app.frame.value?.phase?.ended == true ||
                                app.frame.value?.phase == Phase.TRANSFER
                        }
                        val result = checkNotNull(app.frame.value)
                        route = checkNotNull(result.route)
                        status("chosen $route LAN=${result.lanSampleNanos}")
                        if (route == Route.NEARBY && app.frame.value?.pairingCode != null) status("compare PIN")
                    }
                } else {
                    // Creating a multi-GiB PNG on a slower phone can take longer than
                    // the connection timeout. Wait for the radio phase independently.
                    // Advance Compose's test clock throughout the mosaic animation.
                    rule.waitUntil(timeout) {
                        val phase = app.frame.value?.phase
                        phase?.connecting == true || phase?.ended == true
                    }
                    val prepared = checkNotNull(app.frame.value)
                    assertTrue(prepared.error, prepared.phase.connecting)
                    rule.waitUntil(90_000) { app.frame.value?.pairingCode != null || app.frame.value?.phase?.ended == true }
                    assertNotNull(app.frame.value?.error, app.frame.value?.pairingCode)
                    assertEquals(Phase.APPROVAL, app.frame.value?.phase)
                    rule.onNodeWithText("PIN: ${app.frame.value?.pairingCode}").assertIsDisplayed()
                    checkPromptAfterRecreation { app.frame.value?.pairingCode }
                    if (args.getString("checkPairNotice") == "true") {
                        val prompt = checkNotNull(app.frame.value?.pairingCode)
                        val manager = app.getSystemService(android.app.NotificationManager::class.java)
                        rule.waitUntil(8_000) {
                            manager.activeNotifications.any { it.id == TransferService.PROGRESS_ID &&
                                it.notification.extras.getString(Notification.EXTRA_TITLE) == "相手と同じ番号か確認してください" }
                        }
                        val notice = manager.activeNotifications.single { it.id == TransferService.PROGRESS_ID }
                        val activity = rule.activity
                        rule.runOnUiThread { assertTrue(activity.moveTaskToBack(true)) }
                        rule.waitUntil(5_000) { !app.visible }
                        notice.notification.contentIntent.send()
                        rule.waitUntil(8_000) { app.visible }
                        assertSame(prompt, app.frame.value?.pairingCode)
                        rule.onNodeWithText("相手と合っているか確認してください").assertIsDisplayed()
                        status("pairing notification opened")
                    }
                    status("compare PIN")
                }
            } else {
                val disabled = args.getString("dropBeforeOffer")?.let(Route::valueOf)
                if (disabled != null) {
                    require(racing)
                    // The test driver signals after both paths are visible, before tapping Send.
                    val signal = File(app.cacheDir, "drop-before-offer")
                    try {
                        rule.waitUntil(55_000) { signal.exists() }
                        rule.runOnUiThread { hub.listen(Route.entries.toSet() - disabled, emptySet()) }
                        assertNull(hub.connection(disabled))
                        status("disabled $disabled")
                    } finally {
                        signal.delete()
                    }
                }
                rule.waitUntil(args.getString("offerTimeoutMs")?.toLong() ?: 115_000) { app.hub.incoming.value != null }
                val offer = checkNotNull(app.hub.incoming.value)
                if (racing) route = offer.peer.route
                if (disabled != null) {
                    assertNotEquals(disabled, route)
                    rule.runOnUiThread { hub.listen(Route.entries.toSet(), emptySet()) }
                }
                assertEquals(route, offer.peer.route)
                args.getString("expectDirect")?.let {
                    assertEquals(it.toBooleanStrict(), offer.peer.direct)
                    status("direct receiver " + offer.peer.direct)
                }
                assertTrue("Unexpected sender", offer.peer.alias == partner)
                args.getString("expectedFirst")?.let { file ->
                    assertTrue("Unexpected first attachment", offer.names.firstOrNull() == file)
                }
                if (args.getString("duplicateNames") == "true") {
                    assertEquals(sizes.size, offer.names.size)
                    assertTrue("Select different files with the same name",
                        offer.names.distinct().size < offer.names.size)
                }
                if (args.getString("checkDetails") == "true") {
                    assertEquals(1, offer.names.size)
                    assertEquals(sizes.size, offer.originalNames.size)
                    val count = app.resources.getQuantityString(R.plurals.file_count, sizes.size, sizes.size)
                    rule.onNodeWithContentDescription(app.getString(R.string.incoming_details)).performClick()
                    rule.onNodeWithText(count, substring = true).performScrollTo().assertIsDisplayed()
                    rule.onNodeWithText(offer.names.single()).assertDoesNotExist()
                    offer.originalNames.forEachIndexed { index, name ->
                        if (sizes.size > 1) assertTrue(name.endsWith("-資料 ${index + 1}.bin"))
                        rule.onNodeWithText(name).assertExists()
                    }
                    rule.onNodeWithText(offer.originalNames.last()).performScrollTo().assertIsDisplayed()
                    rule.onNodeWithContentDescription(app.getString(R.string.hide_details)).performClick()
                    rule.onNodeWithText(offer.originalNames.last()).assertDoesNotExist()
                    status("details verified for ${sizes.size} file(s) on $route")
                }
                verifiedOffer = true
                if (route == Route.LAN) {
                    rule.waitUntil(5_000) { hub.connection(Route.QUICK_SHARE) == null && !hub.quickState.value.starting }
                    assertTrue(selected.value.ready)
                    status("other offer protected")
                }
                if (route == Route.LAN) {
                    status("compare ID " + offer.peer.fingerprint.take(12))
                } else {
                    assertTrue(offer.digits?.matches(Regex("[0-9]{4}")) == true)
                    if (!racing) checkPromptAfterRecreation { app.hub.incoming.value }
                    status("compare PIN")
                }
                val offeredAt = android.os.SystemClock.elapsedRealtime()
                if (expected == "reject" || expected == "timeout") {
                    rule.waitUntil(80_000) { app.hub.incoming.value == null }
                    assertNull(app.frame.value)
                    if (expected == "timeout") {
                        assertTrue(android.os.SystemClock.elapsedRealtime() - offeredAt >= 45_000L)
                    }
                    if (route == Route.LAN) {
                        rule.waitUntil(20_000) { hub.quickState.value.ready }
                    }
                    return
                }
            }
            val radioBeforeFailure = hub.connection(route)
            val cancelIntent = args.getString("notificationAt")?.toInt()?.let {
                checkNotification(it, expected == "cancel", timeout)
            }
            args.getString("dropRadioAt")?.toInt()?.let { target ->
                require(route == Route.QUICK_SHARE && expected == "disconnect" && target in 1..90)
                rule.waitUntil(timeout) {
                    val frame = app.frame.value
                    frame != null && (frame.phase.ended || frame.phase == Phase.TRANSFER && frame.percent >= target)
                }
                val before = checkNotNull(app.frame.value)
                assertEquals(Phase.TRANSFER, before.phase)
                stopTestRadio()
                status("radio stopped at ${before.percent}%")
            }
            args.getString("recreateAt")?.toInt()?.let { target ->
                require(target in 1..90)
                rule.waitUntil(timeout) {
                    val frame = app.frame.value
                    frame != null && (frame.phase.ended || frame.phase == Phase.TRANSFER && frame.percent >= target)
                }
                val previous = checkNotNull(app.frame.value)
                assertEquals(previous.error ?: "Use a larger test file", Phase.TRANSFER, previous.phase)
                val connection = checkNotNull(hub.connection(route))
                rule.activityRule.scenario.recreate()
                val current = checkNotNull(app.frame.value)
                assertEquals(route, current.route)
                assertEquals(previous.action, current.action)
                if (current.phase == Phase.TRANSFER) {
                    assertSame(connection, hub.connection(route))
                    assertEquals(previous.total, current.total)
                    assertTrue(current.bytes >= previous.bytes)
                }
                status("recreated at ${previous.percent}%")
            }
            if (!send && route == Route.QUICK_SHARE) {
                // A dismissed or expired offer never starts a transfer. Do not wait for
                // the entire large-file timeout when there is no transfer to observe.
                rule.waitUntil(90_000) { app.frame.value != null }
            }
            val result = waitForResult(timeout)
            if (result.phase == Phase.DONE) {
                assertFalse(app.getSharedPreferences("session", android.content.Context.MODE_PRIVATE).contains("active"))
            }
            if (cancelIntent != null) {
                val manager = app.getSystemService(android.app.NotificationManager::class.java)
                rule.waitUntil(8_000) { manager.activeNotifications.none { it.id == TransferService.PROGRESS_ID } }
                try {
                    cancelIntent.send()
                    fail("Cancel action outlived the transfer")
                } catch (_: PendingIntent.CanceledException) {
                    status("notification released")
                }
            }
            assertEquals(route, result.route)
            if (send && racing && result.lanSampleNanos != null) {
                assertTrue(result.lanSampleNanos > 0)
                assertTrue(result.route == Route.LAN || result.route == Route.NEARBY)
            }
            val phase = when (expected) {
                "cancel" -> Phase.CANCELLED
                "reject", "disconnect", "timeout", "damaged" -> Phase.FAILED
                else -> Phase.DONE
            }
            assertEquals(result.error, phase, result.phase)
            if (phase != Phase.DONE) {
                assertTrue(result.saved.isEmpty())
                if (cancelDuring != null) {
                    rule.runOnUiThread {
                        assertEquals(cancelDuring, cancelledDuring)
                        samples.check(sizes.sum(), false)
                        args.getString("wireSize")?.let { assertEquals(it.toLong(), samples.bytes) }
                    }
                    assertEquals(beforeRows, receivedRows())
                    assertTrue(checkNotNull(Storage(app).work.list()).isEmpty())
                    if (app.visible) rule.waitUntil(25_000) { selected.value.ready }
                    status("no published or pending files after cancellation")
                }
                if (send && expected == "reject") assertEquals("相手が受信を拒否しました", result.error)
                if (send && expected == "timeout") assertEquals("接続がタイムアウトしました", result.error)
                if (args.containsKey("dropRadioAt")) {
                    assertEquals("接続が切れました", result.error)
                    rule.waitUntil(25_000) {
                        hub.connection(route) !== radioBeforeFailure && hub.quickState.value.ready
                    }
                    assertNull(app.frame.value?.pairingCode)
                    assertNull(app.hub.incoming.value)
                    status("ready after interruption")
                }
                if (expected == "damaged") {
                    assertEquals("このPNGからファイルを復元できません", result.error)
                    rule.runOnUiThread {
                        assertFalse("Damaged container treated as an ordinary file", samples.encoded)
                        samples.check(sizes.sum(), false)
                    }
                }
                if (send && phase == Phase.FAILED && route != Route.LAN) {
                    val input = app.files.value.sources
                    assertEquals(sizes.size, input.size)
                    assertFalse("A previous endpoint cannot be reused", app.retryable)
                    if (app.visible) {
                        rule.onNodeWithText("もう一度送信").assertDoesNotExist()
                        rule.onNodeWithText("送信先を選び直す").performScrollTo().performClick()
                        rule.waitUntil(25_000) {
                            app.frame.value == null && (hub.connection(route) as? RadioTransport)?.scanning == true
                        }
                        assertEquals(input, app.files.value.sources)
                        assertNull(app.frame.value?.pairingCode)
                        status("rediscovery with original selection")
                    }
                }
                status(expected)
                if (cancelAt != null) assertEquals(Phase.TRANSFER, cancelledDuring)
                if (reconnect) {
                    assertTrue(result.interruptedTransfer)
                    if (app.frame.value != null) rule.runOnUiThread { app.dismiss() }
                    rule.waitUntil(75_000) {
                        selected.value.ready && selected.value.peers.count { it.alias == partner } == 1
                    }
                    assertEquals(saved.map { it.uri }, app.files.value.sources.map { it.uri })
                    status("reconnecting")
                    rule.onNodeWithText(checkNotNull(partner)).performScrollTo().performClick()
                    rule.waitUntil(90_000) { app.frame.value?.pairingCode != null || app.frame.value?.phase?.ended == true }
                    assertNotNull(app.frame.value?.error, app.frame.value?.pairingCode)
                    status("compare PIN again")
                    val retry = waitForResult(timeout)
                    assertEquals(retry.error, Phase.DONE, retry.phase)
                    status("reconnected and sent")
                }
                return
            }
            assertEquals(if (send) Action.SEND else Action.RECEIVE, result.action)
            if (plain) assertNull(result.cover) else assertNotNull(result.cover)
            rule.runOnUiThread {
                val motion = android.animation.ValueAnimator.areAnimatorsEnabled() && !options.reduced
                samples.check(sizes.sum(), motion)
                args.getString("wireSize")?.let { assertEquals(it.toLong(), samples.bytes) }
                status("bytes verified ${samples.bytes} in ${samples.updates} updates, early cover ${samples.early}")
                if (args.getString("earlyCover") == "true") assertTrue(samples.early)
                if (args.getString("checkCopy") == "true") {
                    assertTrue("No private copy progress after FILE success", samples.copyUpdates > 0)
                    status("private copy ${samples.copyUpdates} updates")
                }
                if (!send) assertFalse("Receiving must not generate a PNG", samples.encoded)
                if (plain) assertNull(samples.firstCover)
                args.getString("expectedCover")?.let {
                    val expectedCover = Preset.valueOf(it).image(app)
                    assertTrue("Wrong PNG after receipt", expectedCover.sameAs(result.cover))
                    if (samples.firstCover != null || motion) {
                        assertTrue("Wrong or missing cover at landing", expectedCover.sameAs(samples.firstCover))
                        assertNotSame("Expected a fresh PNG decode", samples.firstCover, result.cover)
                    }
                }
            }
            if (!send) verifyRestored(result, sizes)
            if (originalLan != null) {
                val manager = app.getSystemService(ConnectivityManager::class.java)
                rule.waitUntil(60_000) {
                    val current = manager.activeNetwork
                    hub.lanState.value.ready && hub.lanState.value.local?.address == originalLan.address &&
                        manager.getNetworkCapabilities(current)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                        manager.getLinkProperties(current)?.linkAddresses?.any {
                            it.address.hostAddress == originalLan.address
                        } == true && hub.quickState.value.ready
                }
                val local = checkNotNull(hub.lanState.value.local)
                val client = LocalClient(local, androidIdentity(), checkNotNull(manager.activeNetwork).socketFactory)
                val peer = runBlocking { client.register(local.address, local.port, originalLan.fingerprint) }
                assertEquals(local.alias, peer.alias)
                status("original LAN registration verified")
            }
            if (route == Route.LAN && app.visible) {
                rule.waitUntil(25_000) { hub.quickState.value.ready }
                status("both radios restored")
            }
            status("done")
        } finally {
            rule.runOnUiThread {
                observer.cancel()
                // A notification or rotation assertion can fail after the file has been published.
                val frame = app.frame.value
                if (verifiedOffer && frame?.action == Action.RECEIVE &&
                    frame.route == route && frame.peer == partner) saved += frame.saved + frame.encodedCopies
                app.cancel()
                app.hub.dismiss()
                app.dismiss()
                app.clearSelection()
                app.prefs.update(options)
            }
            // The instrumentation process may exit while a backgrounded activity still
            // has pending apply() writes. Flush the restored options before exiting.
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val preferences = context.getSharedPreferences("yajudrop", android.content.Context.MODE_PRIVATE)
            val restored = preferences.edit().commit()
            saved.forEach { app.contentResolver.delete(it.uri, null, null) }
            generated.deleteRecursively()
            assertTrue("Could not save restored preferences", restored)
        }
    }

    /** Leave the app, then tap its actual ongoing notification or its cancel action. */
    private fun checkNotification(percent: Int, cancel: Boolean, timeout: Long): PendingIntent {
        require(percent in 1..80)
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        assertTrue("Allow notifications on this test device", manager.areNotificationsEnabled())
        rule.waitUntil(timeout) {
            val frame = app.frame.value
            frame != null && (frame.phase.ended || frame.phase == Phase.TRANSFER && frame.percent >= percent)
        }
        val before = checkNotNull(app.frame.value)
        assertEquals("Use a larger file", Phase.TRANSFER, before.phase)
        val route = checkNotNull(before.route)
        val connection = checkNotNull(app.hub.connection(route))
        val activity = rule.activity
        rule.runOnUiThread { assertTrue(activity.moveTaskToBack(true)) }
        rule.waitUntil(5_000) { !app.visible }
        fun transferNotice() = manager.activeNotifications.singleOrNull {
            it.id == TransferService.PROGRESS_ID
        }?.notification?.takeIf {
            it.extras.getString(Notification.EXTRA_TITLE) == app.getString(before.statusRes) &&
                it.extras.getInt(Notification.EXTRA_PROGRESS) > 0
        }
        rule.waitUntil(8_000) { transferNotice() != null }
        val notification = checkNotNull(transferNotice())
        val shown = notification.extras.getInt(Notification.EXTRA_PROGRESS)
        assertEquals(100, notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertEquals(Notification.CATEGORY_PROGRESS, notification.category)
        assertEquals("${app.getString(route.titleRes)} · $shown%", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertTrue(notification.flags and Notification.FLAG_FOREGROUND_SERVICE != 0)
        assertEquals(app.packageName, notification.contentIntent.creatorPackage)
        val action = checkNotNull(notification.actions).single { it.title.toString() == "キャンセル" }
        assertEquals(app.packageName, action.actionIntent.creatorPackage)
        assertTrue(shown in 1..checkNotNull(app.frame.value).percent)
        status("notification " + (if (cancel) "cancel" else "open") + " at $shown%")
        if (args.getString("invokeNotification") == "true") {
            // Use the real PendingIntent registered with Android. This tests its action;
            // an end-to-end tap in the vendor's shade is a separate manual check.
            (if (cancel) action.actionIntent else notification.contentIntent).send()
        }
        rule.waitUntil(30_000) { if (cancel) app.frame.value?.phase?.ended == true else app.visible }
        val after = checkNotNull(app.frame.value)
        assertEquals(before.route, after.route)
        if (cancel) {
            assertEquals(Phase.CANCELLED, after.phase)
            assertFalse(app.visible)
        } else {
            assertEquals("Use a larger file", Phase.TRANSFER, after.phase)
            assertSame(connection, app.hub.connection(checkNotNull(after.route)))
            assertTrue(after.bytes >= before.bytes)
            assertEquals(before.total, after.total)
        }
        return action.actionIntent
    }

    private fun checkPromptAfterRecreation(prompt: () -> Any?) {
        if (args.getString("recreatePrompt") != "true") return
        val before = checkNotNull(prompt())
        rule.activityRule.scenario.recreate()
        rule.waitForIdle()
        assertSame(before, prompt())
        rule.onNodeWithText(if (before is String) "PIN: $before" else "相手と同じ番号か確認してください").assertIsDisplayed()
        status("confirmation restored")
    }

    @Test fun sendToQuickShare() = exercise(true)
    @Test fun receiveFromQuickShare() = exercise(false)

    // Inspect exactly the state consumed by ProgressScreen. Keep only counters, even during
    // long transfers, and report failures on the test thread rather than inside the app.
    private class TransferSamples {
        var updates = 0
        var bytes = 0L
        var early = false
        var encoded = false
        var copyUpdates = 0
        var firstCover: android.graphics.Bitmap? = null
        private var total = 0L
        private var invalid = false
        private var finished = false

        fun see(frame: Frame) {
            if (frame.phase == Phase.ENCODE) encoded = true
            if (frame.phase == Phase.READ && !encoded && frame.action == Action.RECEIVE &&
                frame.total == total && frame.bytes in 1 until total) {
                if (frame.percent != minOf(99L, frame.bytes * 100 / total).toInt()) invalid = true
                copyUpdates++
            }
            if (frame.phase != Phase.TRANSFER || (frame.total == 0L && !frame.finished)) return
            if (frame.highBandwidth == false && frame.total > 1_000_000 &&
                frame.measuredAt - frame.started < 60_000 && frame.remainingSeconds != null) invalid = true
            if (frame.cover != null) {
                if (frame.bytes < frame.total) early = true
                if (firstCover == null) firstCover = frame.cover
            }
            if (frame.bytes !in bytes..frame.total || (total != 0L && total != frame.total)) invalid = true
            if (frame.finished) {
                finished = true
                if (frame.bytes != frame.total || frame.fraction != 1f || frame.percent != 100) invalid = true
            } else {
                val actual = frame.bytes.toDouble() / frame.total
                if (frame.percent != minOf(99L, frame.bytes * 100 / frame.total).toInt()) invalid = true
                if (frame.fraction >= 1f || kotlin.math.abs(frame.fraction - minOf(actual, 0.99)) > 1e-6) invalid = true
            }
            bytes = frame.bytes
            total = frame.total
            updates++
        }

        fun check(minimum: Long, motion: Boolean) {
            assertFalse("Reported progress disagreed with transfer counters", invalid)
            assertTrue("Missing transfer progress", updates > 0)
            assertTrue("Missing payload bytes", total >= minimum)
            if (motion) {
                assertEquals(total, bytes)
                assertTrue("Transfer was never marked complete", finished)
            }
        }
    }
}
