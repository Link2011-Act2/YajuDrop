package jp.linkserver.yajudrop.transfer.quickshare

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.*
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import jp.linkserver.yajudrop.transfer.TransferStopped
import java.util.concurrent.CopyOnWriteArraySet

/** Nearby and independent Quick Share share Android's per-app BLE scan quota. */
@SuppressLint("MissingPermission")
internal object DiscoveryScan {
    val nearby = ParcelUuid.fromString("f422c519-e47a-4ae8-9044-9c67657ba701")
    val quick = ParcelUuid.fromString("0000fef3-0000-1000-8000-00805f9b34fb")

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<ScanCallback>()
    private var active: ScanCallback? = null
    private var scanner: BluetoothLeScanner? = null
    private val release = Runnable { if (listeners.isEmpty()) stop() }

    fun subscribe(adapter: BluetoothAdapter, listener: ScanCallback) {
        main.removeCallbacks(release)
        if (active == null) start(adapter, retry = true)
        listeners += listener
    }

    fun unsubscribe(listener: ScanCallback, refresh: Boolean = false) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { unsubscribe(listener, refresh) }
            return
        }
        if (!listeners.remove(listener) || listeners.isNotEmpty()) return
        // A route change or a quick return to the picker keeps the registration,
        // never the old listeners, identities or outstanding GATT probes.
        if (refresh) stop() else main.postDelayed(release, 2500)
    }

    private fun stop() {
        val old = active ?: return
        active = null
        main.removeCallbacksAndMessages(old)
        runCatching { scanner?.stopScan(old) }
        scanner = null
    }

    private fun fail(code: Int) {
        stop()
        val current = listeners.toList()
        listeners.clear()
        current.forEach { it.onScanFailed(code) }
    }

    private fun start(adapter: BluetoothAdapter, retry: Boolean) {
        val source = adapter.bluetoothLeScanner ?: throw TransferStopped()
        val extended = adapter.isLeExtendedAdvertisingSupported
        val services = mutableListOf(nearby, quick, NearbyExtras.playback)
        if (extended) services.addAll(listOf(NearbyExtras.service, NearbyExtras.calibration))
        val filters = services.map { ScanFilter.Builder().setServiceData(it, byteArrayOf()).build() }
        val settings = ScanSettings.Builder().setLegacy(!extended)
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        val callback = object : ScanCallback() {
            private var waiting = retry

            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (active !== this) return
                if (waiting) {
                    waiting = false
                    main.removeCallbacksAndMessages(this)
                }
                listeners.forEach { it.onScanResult(callbackType, result) }
            }

            override fun onScanFailed(errorCode: Int) {
                if (active !== this) return
                if (waiting && errorCode == SCAN_FAILED_SCANNING_TOO_FREQUENTLY) return
                fail(errorCode)
            }
        }
        source.startScan(filters, settings, callback)
        scanner = source
        active = callback
        // Some Android stacks log status 6 without calling onScanFailed. Give a
        // completely silent scan one retry after the registration window expires.
        if (retry) main.postDelayed({
            if (active !== callback) return@postDelayed
            stop()
            if (listeners.isNotEmpty()) {
                linkTrace { "retry silent BLE scan" }
                try {
                    start(adapter, retry = false)
                } catch (_: Exception) {
                    fail(ScanCallback.SCAN_FAILED_INTERNAL_ERROR)
                }
            }
        }, callback, 31_000)
    }
}
