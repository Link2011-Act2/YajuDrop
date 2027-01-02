package jp.linkserver.yajudrop

import android.os.SystemClock.elapsedRealtime
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.yajudrop.container.*
import jp.linkserver.yajudrop.data.Preset
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.quickshare.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.SequenceInputStream
import java.util.Collections
import java.util.UUID

/** Opt-in two-phone transport test. Use -e direct yes and optionally -e mib 256 on both phones. */
class NearbyPairTest {
    @Test fun directCapabilities() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("probe") == "yes")
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 36)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val wifi = context.getSystemService(android.net.wifi.WifiManager::class.java)
        val p2p = context.getSystemService(android.net.wifi.p2p.WifiP2pManager::class.java)
        fun report(value: String) = InstrumentationRegistry.getInstrumentation().sendStatus(2,
            android.os.Bundle().apply { putString("sample", value) })
        report("6GHz=${wifi.is6GHzBandSupported} R2=${p2p.isWiFiDirectR2Supported} PCC=${p2p.isPccModeSupported}")
        for (mode in listOf(android.net.wifi.WifiAvailableChannel.OP_MODE_WIFI_DIRECT_GO,
            android.net.wifi.WifiAvailableChannel.OP_MODE_WIFI_DIRECT_CLI)) {
            for (usable in listOf(true, false)) {
                val channels = runCatching {
                    if (usable) wifi.getUsableChannels(8, mode) else wifi.getAllowedChannels(8, mode)
                }.map { list -> list.map { it.frequencyMhz } }
                report("mode=$mode usable=$usable channels=$channels")
            }
        }
    }

    @Test fun sixGHzGroup() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("probe") == "yes")
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 36)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        runBlocking {
            for (mhz in listOf(0, 5975)) {
                val name = "DIRECT-" + UUID.randomUUID().toString().replace("-", "").take(16)
                val result = runCatching {
                    context.withDirectGroup(name, DirectOffer.secret(), true, mhz, retryBand = false, sixGHz = true) {
                        it.frequency
                    }
                }
                InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                    putString("sample", "R2 requested=$mhz result=$result")
                })
                delay(700)
            }
        }
    }

    @Test fun exchange() {
        val args = InstrumentationRegistry.getArguments()
        val key = args.getString("pairKey")
        assumeTrue(key?.matches(Regex("[a-f0-9]{8}")) == true)
        val first = args.getString("first") == "yes"
        val direct = args.getString("direct") == "yes"
        val full = direct || args.getString("full") == "yes"
        val rounds = args.getString("rounds", "3").toInt()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdir() }
        fun name(side: Boolean) = if (side) "Nothing Phone (4a)" else "Nothing Phone (2a)"
        val alias = name(first)
        val partner = name(!first)
        val fileName = "YajuDrop-$key.png"
        val file = File(dir, fileName)
        val peers = Channel<Peer>(Channel.CONFLATED)
        val offers = Channel<Incoming>(1)
        val motion = Channel<NearbyExtra>(32)
        val radio = OpenYjtnpTransport(context, alias, LinkRoles.advertise(Endpoint.encode(alias), false),
            { if (it.alias == if (full) partner else "Nothing Phone") peers.trySend(it) }, {},
            { it.peer.alias == partner && it.names == listOf(fileName) && it.size == file.length() && offers.trySend(it).isSuccess },
            {}, { peers.close(IllegalStateException("scan failed")) }) { motion.trySend(it.packet) }
        fun report(message: String) = InstrumentationRegistry.getInstrumentation().sendStatus(2,
            android.os.Bundle().apply { putString("sample", message) })
        var start = 0L
        val events = object : TransferEvents {
            var currentLink: TransferLink? = null
            var started = 0L
            var last = 0L
            var longestGap = 0L
            var finished = 0L
            override fun link(info: TransferLink) {
                currentLink = info
                report("medium=${info.medium} frequency=${info.frequency} ipv6=${info.ipv6} owner=${info.groupOwner}")
            }
            override fun bytes(done: Long, total: Long, highBandwidth: Boolean?) {
                if (direct) {
                    val now = elapsedRealtime()
                    if (done == 0L) {
                        started = now
                        longestGap = 0
                    } else {
                        longestGap = maxOf(longestGap, now - last)
                        if (done == total) finished = now
                    }
                    last = now
                }
                if (direct && done > 0) {
                    check(highBandwidth == true) { "Expected Wi-Fi Direct" }
                    val link = checkNotNull(currentLink)
                    check(link.medium == TransferMedium.DIRECT && link.frequency > 0 && link.ipv6 != null)
                    checkNotNull(link.groupOwner)
                }
            }
            override fun preset(id: String) {}
            override suspend fun confirm(alias: String, digits: String): Boolean {
                check(alias == partner && digits.length == 4)
                report("pinMs=" + (elapsedRealtime() - start))
                return true
            }
        }
        try {
            val data = key!!.repeat(if (direct) 128 * 1024 else 1).encodeToByteArray()
            val mib = args.getString("mib", "64").toInt()
            require(mib in 1..512)
            val blocks = List(if (direct) mib else 1) { data.inputStream() }
            val part = SequenceInputStream(Collections.enumeration(blocks)).use {
                it.stage(File(dir, "fixture"), "test.txt", "text/plain")
            }
            file.outputStream().use { OpenINMU.encode(Preset.MUR.png(context), Preset.MUR.id, listOf(part), it) }
            val expected = sha()
            file.inputStream().use { it.pump(MAX_CONTENT) { bytes, n, _ -> expected.update(bytes, 0, n) } }
            val digest = expected.digest()
            runBlocking {
                radio.start()
                val began = elapsedRealtime()
                withContext(Dispatchers.Main) { radio.discover() }
                var peer = withTimeout(20000) { peers.receive() }
                report("foundMs=" + (elapsedRealtime() - began))
                if (args.getString("rotate") == "yes") {
                    repeat(2) { turn ->
                        if (first == (turn == 0)) {
                            delay(1500)
                            withContext(Dispatchers.Main) {
                                repeat(18) { radio.rotate(it * 10f, false); delay(120) }
                                radio.rotate(180f, true)
                            }
                        } else {
                            var updates = 0
                            withTimeout(9000) {
                                while (true) {
                                    val sample = motion.receive()
                                    check(sample.alias == partner)
                                    if (sample.released) {
                                        // A later release packet includes the rotation since finger-up.
                                        check(checkNotNull(sample.angle) in 180f..207f)
                                        break
                                    }
                                    updates++
                                }
                            }
                            report("rotationUpdates=$updates released=180")
                            check(updates > 0)
                        }
                    }
                }
                repeat(rounds * 2) { index ->
                    events.currentLink = null
                    if (first == (index % 2 == 0)) {
                        delay(1200)
                        peer = peers.tryReceive().getOrNull() ?: peer
                        start = elapsedRealtime()
                        withTimeout(20000L + (mib - 64).coerceAtLeast(0) * 100L) {
                            radio.send(peer, Outgoing(file, fileName), events)
                        }
                        val end = elapsedRealtime()
                        report("sentMs=" + (end - start))
                        if (direct) report("send bytes=${file.length()} dataMs=${end - events.started} writeMs=${events.finished - events.started} gapMs=${events.longestGap}")
                    } else {
                        val result = withTimeout(25000L + (mib - 64).coerceAtLeast(0) * 100L) {
                            offers.receive().receive(dir, events).single()
                        }
                        check(result.entry.sha256.contentEquals(digest))
                        if (direct) report("receive readMs=${events.finished - events.started} gapMs=${events.longestGap}")
                        result.file.delete()
                        report("verified")
                    }
                }
                delay(500)
            }
        } finally {
            runBlocking { withContext(Dispatchers.Main) { radio.close() } }
            dir.deleteRecursively()
        }
    }
}
