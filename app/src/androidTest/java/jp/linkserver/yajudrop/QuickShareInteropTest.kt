package jp.linkserver.yajudrop

import android.os.Bundle
import android.util.Base64
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.yajudrop.data.*
import jp.linkserver.yajudrop.session.*
import jp.linkserver.yajudrop.transfer.RadioTransport
import jp.linkserver.yajudrop.transfer.Route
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

    /** Keep the other device's receive screen open. This test never sends a connection request. */
    @Test fun rediscoverStockPeer() {
        val partner = targetName()
        Assume.assumeTrue(!partner.isNullOrBlank())
        val rounds = args.getString("scanRounds", "0").toInt()
        Assume.assumeTrue(rounds != 0)
        require(rounds in 1..12)
        val options = app.prefs.options.value
        val hub = app.hub
        val input = File.createTempFile("discovery", ".txt", app.cacheDir)
        var fixture: Saved? = null
        try {
            input.writeText("Quick Share")
            val file = Storage(app).save(listOf(Output(input, input.name, "text/plain", false)), { _, _ -> }, {}).single()
            fixture = file
            rule.runOnUiThread {
                app.prefs.update(options.copy(alias = "YajuDrop-QA", route = Route.LAN, quickShare = true))
                app.select(listOf(file.uri))
            }
            rule.waitUntil(30_000) { app.files.value.preview != null &&
                hub.nearbyState.value.ready && hub.quickState.value.ready }
            val radio = hub.connection(Route.QUICK_SHARE) as RadioTransport
            val misses = mutableListOf<Int>()
            for (round in 1..rounds) {
                val start = android.os.SystemClock.elapsedRealtime()
                rule.onNode(hasText(Route.QUICK_SHARE.title) and isSelectable()).performClick()
                rule.waitUntil(30_000) {
                    hub.quickState.value.peers.any { it.alias == partner } ||
                        android.os.SystemClock.elapsedRealtime() - start >= 25_000
                }
                val elapsed = android.os.SystemClock.elapsedRealtime() - start
                val found = hub.quickState.value.peers.any { it.alias == partner }
                if (!found) misses += round
                status("scan $round found=$found in ${elapsed}ms")
                assertTrue(hub.quickState.value.peers.all { it.route == Route.QUICK_SHARE })
                rule.onNode(hasText(Route.LAN.title) and isSelectable()).performClick()
                rule.waitUntil(5_000) { !radio.scanning && hub.quickState.value.peers.isEmpty() }
                assertSame(radio, hub.connection(Route.QUICK_SHARE))
                assertTrue(hub.nearbyState.value.ready)
            }
            assertTrue("Discovery missed attempts $misses", misses.isEmpty())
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

    private fun exercise(send: Boolean) {
        val partner = targetName()
        Assume.assumeTrue(!partner.isNullOrBlank())
        val route = Route.valueOf(args.getString("transport", "QUICK_SHARE"))
        val enabled = args.getString("quickEnabled", "true").toBooleanStrict()
        require(enabled || route != Route.QUICK_SHARE)
        val alias = args.getString("localAlias", "YajuDrop-QA")
        val hub = app.hub
        val selected = when (route) {
            Route.QUICK_SHARE -> hub.quickState
            Route.NEARBY -> hub.nearbyState
            Route.LAN -> hub.lanState
        }
        val options = app.prefs.options.value
        val generated = File(app.cacheDir, "YajuDrop-QS-" + UUID.randomUUID() + ".bin")
        val saved = mutableListOf<Saved>()
        val counts = args.getString("blocks", "32").split(',').map(String::toInt)
        require(counts.size in 1..256 && counts.all { it in 0..32768 })
        require(counts.sum() <= 32768 && (!send || counts.size == 1))
        val expected = args.getString("expect", "done")
        val samples = TransferSamples()
        val reportPhases = args.getString("reportPhases") == "true"
        val observer = app.scope.launch {
            var previous: Phase? = null
            app.frame.collect { frame ->
                if (frame?.route == route) {
                    samples.see(frame)
                    if (reportPhases && previous != frame.phase) {
                        status("phase ${frame.phase.name} at ${android.os.SystemClock.elapsedRealtime()}")
                        previous = frame.phase
                    }
                }
            }
        }
        try {
            rule.runOnUiThread {
                app.prefs.update(options.copy(alias = alias, route = Route.LAN, quickShare = enabled,
                    preset = args.getString("preset")?.let(Preset::valueOf) ?: Preset.MUR,
                    history = false, retainPng = false))
            }
            rule.waitForIdle()
            rule.waitUntil(30_000) {
                selected.value.ready && hub.quickState.value.ready == enabled && hub.nearbyState.value.ready &&
                    (route != Route.LAN || hub.lanState.value.local?.alias == alias)
            }
            if (!enabled) assertNull(hub.connection(Route.QUICK_SHARE))
            status("ready")
            if (route == Route.LAN) {
                status("local ID " + checkNotNull(selected.value.local).fingerprint.take(12))
            }
            if (send) {
                val buffer = ByteArray(65536) { it.toByte() }
                generated.outputStream().use { output -> repeat(counts.single()) { output.write(buffer) } }
                saved += Storage(app).save(listOf(Output(generated, generated.name, BINARY, false)), { _, _ -> }, {})
                rule.runOnUiThread { app.select(listOf(saved.first().uri)) }
                rule.waitUntil(12000) { app.files.value.preview != null }
                rule.onNode(hasText(route.title) and isSelectable()).performClick()
                rule.onNode(hasText(route.title) and isSelected()).assertIsDisplayed()
                rule.waitUntil(50_000) { selected.value.peers.any { it.alias == partner } }
                status("discovered")
                val peer = selected.value.peers.single { it.alias == partner }
                assertEquals(route, peer.route)
                rule.onNodeWithText(peer.alias).performScrollTo().performClick()
                if (route == Route.LAN) {
                    status("compare ID " + peer.fingerprint.take(12))
                } else {
                    rule.waitUntil(90_000) { app.confirm.value != null || app.frame.value?.phase?.ended == true }
                    assertNotNull(app.frame.value?.error, app.confirm.value)
                    status("compare PIN")
                }
            } else {
                rule.waitUntil(115_000) { app.hub.incoming.value != null }
                val offer = checkNotNull(app.hub.incoming.value)
                assertEquals(route, offer.peer.route)
                assertTrue("Unexpected sender", offer.peer.alias == partner)
                args.getString("expectedFirst")?.let { file ->
                    assertTrue("Unexpected first attachment", offer.names.firstOrNull() == file)
                }
                if (route == Route.LAN) {
                    status("compare ID " + offer.peer.fingerprint.take(12))
                } else {
                    assertTrue(offer.digits?.matches(Regex("[0-9]{4}")) == true)
                    status("compare PIN")
                }
                val offeredAt = android.os.SystemClock.elapsedRealtime()
                if (expected == "reject" || expected == "timeout") {
                    rule.waitUntil(80_000) { app.hub.incoming.value == null }
                    assertNull(app.frame.value)
                    if (expected == "timeout") {
                        assertTrue(android.os.SystemClock.elapsedRealtime() - offeredAt >= 45_000L)
                    }
                    return
                }
            }
            rule.waitUntil(args.getString("transferTimeoutMs")?.toLong() ?: 300_000L) {
                // Avoid driving Compose's test clock continuously while only the service is visible.
                if (!app.visible) runBlocking {
                    withTimeoutOrNull(750) { app.frame.first { it?.phase?.ended == true } }
                }
                app.frame.value?.phase?.ended == true
            }
            val result = checkNotNull(app.frame.value)
            saved += result.saved
            assertEquals(route, result.route)
            val phase = when (expected) {
                "cancel" -> Phase.CANCELLED
                "reject", "disconnect", "timeout" -> Phase.FAILED
                else -> Phase.DONE
            }
            assertEquals(result.error, phase, result.phase)
            if (phase != Phase.DONE) {
                assertTrue(result.saved.isEmpty())
                status(expected)
                return
            }
            assertEquals(if (send) Action.SEND else Action.RECEIVE, result.action)
            assertNotNull(result.cover)
            rule.runOnUiThread {
                samples.check(counts.sum() * 65536L, android.animation.ValueAnimator.areAnimatorsEnabled() && !options.reduced)
                status("bytes verified ${samples.bytes} in ${samples.updates} updates, early cover ${samples.early}")
                if (args.getString("earlyCover") == "true") assertTrue(samples.early)
                if (args.getString("checkCopy") == "true") {
                    assertTrue("No private copy progress after FILE success", samples.copyUpdates > 0)
                    status("private copy ${samples.copyUpdates} updates")
                }
                args.getString("ordinary")?.let {
                    assertEquals(it.toBooleanStrict(), samples.encoded)
                }
                args.getString("expectedCover")?.let {
                    val expectedCover = Preset.valueOf(it).image(app)
                    assertTrue(expectedCover.sameAs(samples.firstCover))
                    assertTrue(expectedCover.sameAs(result.cover))
                    assertNotSame(samples.firstCover, result.cover)
                }
            }
            if (!send) {
                assertEquals(counts.size, result.saved.size)
                assertEquals(counts.size, result.saved.map { it.uri }.distinct().size)
                val remaining = counts.toMutableList()
                val pattern = ByteArray(65536) { it.toByte() }
                val buffer = ByteArray(65536)
                for (output in result.saved) {
                    val digest = MessageDigest.getInstance("SHA-256")
                    var length = 0L
                    app.contentResolver.openInputStream(output.uri)!!.use { input ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            digest.update(buffer, 0, n)
                            length += n
                        }
                    }
                    val blocks = (length / pattern.size).toInt()
                    assertEquals(length, blocks * pattern.size.toLong())
                    assertTrue(remaining.remove(blocks))
                    val expectedDigest = MessageDigest.getInstance("SHA-256")
                    repeat(blocks) { expectedDigest.update(pattern) }
                    assertArrayEquals(expectedDigest.digest(), digest.digest())
                }
                status("digest verified for ${counts.size} file(s)")
            }
            status("done")
        } finally {
            rule.runOnUiThread {
                observer.cancel()
                app.cancel()
                app.hub.dismiss()
                app.dismiss()
                app.clearSelection()
                app.prefs.update(options)
            }
            saved.forEach { app.contentResolver.delete(it.uri, null, null) }
            generated.delete()
        }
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
            if (frame.phase == Phase.VERIFY && !encoded && frame.action == Action.RECEIVE &&
                frame.total == total && frame.bytes in 1 until total) {
                if (frame.percent != minOf(99L, frame.bytes * 100 / total).toInt()) invalid = true
                copyUpdates++
            }
            if (frame.phase != Phase.TRANSFER || (frame.total == 0L && !frame.finished)) return
            if (frame.cover != null && frame.bytes < frame.total) {
                early = true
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
