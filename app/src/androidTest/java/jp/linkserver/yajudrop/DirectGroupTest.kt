package jp.linkserver.yajudrop

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.yajudrop.transfer.quickshare.withDirectGroup
import kotlinx.coroutines.runBlocking
import org.junit.Assume
import org.junit.Test
import java.net.*

/** Opt-in paired throughput check using synthetic bytes and a fresh shared test key. */
class DirectGroupTest {
    @Test fun benchmark() {
        val args = InstrumentationRegistry.getArguments()
        val key = args.getString("groupKey")
        Assume.assumeTrue(key != null)
        requireNotNull(key)
        require(key.matches(Regex("[a-f0-9]{48}")))
        val host = args.getString("host") == "true"
        val inst = InstrumentationRegistry.getInstrumentation()
        val start = SystemClock.elapsedRealtime()
        fun report(value: String) = inst.sendStatus(0, Bundle().apply { putString("p2p", value) })
        runBlocking {
            val frequency = args.getString("freq", "0").toInt()
            require(frequency == 0 || frequency in 5000..5895)
            inst.targetContext.withDirectGroup("DIRECT-${key.take(16)}", key.drop(16), host,
                frequency) { link ->
                report("ready ${link.frequency} MHz in ${SystemClock.elapsedRealtime() - start}ms")
                val port = 44192
                if (host) ServerSocket(port, 1, link.local).use {
                    it.soTimeout = 12000
                    exercise(it.accept(), true, ::report)
                } else link.withOwnerSocket(port) { exercise(it, false, ::report) }
            }
        }
    }

    private fun exercise(socket: Socket, host: Boolean, report: (String) -> Unit) {
        socket.use {
            it.soTimeout = 5000
            val input = java.io.DataInputStream(it.getInputStream())
            val output = it.getOutputStream()
            val buffer = ByteArray(65536) { i -> i.toByte() }
            for (send in listOf(host, !host)) {
                val then = SystemClock.elapsedRealtime()
                if (send) {
                    repeat(1024) { output.write(buffer) }
                    check(input.read() == 1)
                } else {
                    repeat(1024) { input.readFully(buffer) }
                    output.write(1)
                }
                report("send=$send 64MiB in ${SystemClock.elapsedRealtime() - then}ms")
            }
        }
    }
}
