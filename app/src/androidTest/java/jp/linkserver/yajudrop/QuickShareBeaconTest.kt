package jp.linkserver.yajudrop

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.os.Bundle
import android.os.ParcelUuid
import android.util.Base64
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Opt-in radio check in an isolated pair of phones. The other phone opens its send sheet.
 * Record only public format bits, never a Bluetooth address, name, certificate or token.
 */
@RunWith(AndroidJUnit4::class)
class QuickShareBeaconTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun fastInitiation() {
        val args = InstrumentationRegistry.getArguments()
        val expected = args.getString("beacon")
        Assume.assumeTrue(expected in listOf("present", "silent", "absent"))
        val model = byteArrayOf(0xfc.toByte(), 0x12, 0x8e.toByte())
        val result = observe("fe2c", model) { data ->
            if (data.size < 5 || !model.indices.all { data[it] == model[it] }) return@observe null
            val flags = data[3].toInt() and 255
            val version = flags ushr 5
            val type = (flags ushr 2) and 7
            "v=$version type=$type length=${data.size}"
        }
        when (expected) {
            "present" -> assertTrue(result, result.startsWith("v="))
            "silent" -> assertTrue(result, result.startsWith("v=0 type=1 "))
            "absent" -> assertEquals("none", result)
        }
    }

    /** BLE service membership is a probabilistic hint. It cannot authenticate a peer. */
    @Test fun connectionsAdvertisement() {
        val expected = InstrumentationRegistry.getArguments().getString("connectionsBeacon")
        Assume.assumeTrue(expected == "sharing")
        fun serviceId(name: String) = MessageDigest.getInstance("SHA-256")
            .digest(name.toByteArray()).copyOf(3)
        val quickId = serviceId("NearbySharing")
        val result = observe("fef3", byteArrayOf(), { "timeout sharing=false" }) { data ->
            val header = when (data.size) {
                15, 17 -> data
                in 20..24 -> runCatching { Base64.decode(data, Base64.URL_SAFE or Base64.NO_WRAP) }.getOrNull()
                else -> data.takeIf { it.size > 24 }
            } ?: return@observe null
            if (header.size < 15 || (header[0].toInt() and 0xe0) != 0x40) return@observe null
            // Google Nearby BLE V2, bloom_filter.cc. For the sharing service ID
            // the five bit positions are fixed (Murmur3 x64 128, seed 0, 80 bits).
            fun present(vararg bits: Int) = bits.all {
                (header[1 + it / 8].toInt() and (1 shl (it % 8))) != 0
            }
            // Extended (non-fast) advertisements can carry one service directly.
            val extended = header.size > 24
            val currentQuick: Boolean
            if (extended) {
                if (header[0].toInt() and 2 != 0) return@observe null
                val id = header.copyOfRange(1, 4)
                currentQuick = id.contentEquals(quickId)
            } else {
                currentQuick = present(5, 28, 33, 56, 57)
            }
            if (currentQuick) "sharing=true extended=$extended" else null
        }
        assertTrue(result, result.startsWith("sharing="))
    }

    @SuppressLint("MissingPermission") // The operator grants the same runtime permissions as discovery.
    private fun observe(service: String, prefix: ByteArray, timeout: () -> String = { "none" },
        inspect: (ByteArray) -> String?): String {
        val manager = rule.activity.getSystemService(BluetoothManager::class.java)
        val scanner = checkNotNull(manager.adapter.bluetoothLeScanner)
        val uuid = ParcelUuid.fromString("0000$service-0000-1000-8000-00805f9b34fb")
        val filter = ScanFilter.Builder().setServiceData(uuid, prefix).build()
        val results = ArrayBlockingQueue<String>(1)
        val listener = object : ScanCallback() {
            override fun onScanFailed(errorCode: Int) {
                results.offer("scan failed $errorCode")
            }
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val data = result.scanRecord?.getServiceData(uuid) ?: return
                inspect(data)?.let { results.offer(it) }
            }
        }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setLegacy(!manager.adapter.isLeExtendedAdvertisingSupported).build()
        val runner = InstrumentationRegistry.getInstrumentation()
        try {
            scanner.startScan(listOf(filter), settings, listener)
            runner.sendStatus(0, Bundle().apply { putString("quick", "listening") })
            val result = results.poll(15, TimeUnit.SECONDS) ?: timeout()
            runner.sendStatus(0, Bundle().apply { putString("quick", result) })
            return result
        } finally {
            scanner.stopScan(listener)
        }
    }
}
