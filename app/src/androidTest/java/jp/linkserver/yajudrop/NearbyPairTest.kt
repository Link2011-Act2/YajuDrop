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
import java.util.UUID

/** Opt-in two-phone transport test. Never publishes received content or touches user preferences. */
class NearbyPairTest {
    @Test fun exchange() {
        val args = InstrumentationRegistry.getArguments()
        val key = args.getString("pairKey")
        assumeTrue(key?.matches(Regex("[a-f0-9]{8}")) == true)
        val first = args.getString("first") == "yes"
        val full = args.getString("full") == "yes"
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
            override fun bytes(done: Long, total: Long, highBandwidth: Boolean?) {}
            override fun preset(id: String) {}
            override suspend fun confirm(alias: String, digits: String): Boolean {
                check(alias == partner && digits.length == 4)
                report("pinMs=" + (elapsedRealtime() - start))
                return true
            }
        }
        try {
            val part = key!!.byteInputStream().stage(File(dir, "fixture"), "test.txt", "text/plain")
            file.outputStream().use { OpenINMU.encode(Preset.MUR.png(context), Preset.MUR.id, listOf(part), it) }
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
                    if (first == (index % 2 == 0)) {
                        delay(1200)
                        peer = peers.tryReceive().getOrNull() ?: peer
                        start = elapsedRealtime()
                        withTimeout(20000) { radio.send(peer, Outgoing(file, fileName), events) }
                        report("sentMs=" + (elapsedRealtime() - start))
                    } else {
                        val result = withTimeout(25000) { offers.receive().receive(dir, events).single() }
                        check(result.file.readBytes().contentEquals(file.readBytes()))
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
