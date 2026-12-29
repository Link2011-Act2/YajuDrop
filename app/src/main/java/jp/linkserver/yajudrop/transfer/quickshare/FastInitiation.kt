package jp.linkserver.yajudrop.transfer.quickshare

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.Context
import android.os.ParcelUuid
import android.os.SystemClock

/**
 * Stock Android advertises the Quick Share model ID on Fast Pair service data when its
 * send sheet opens. This is a wake-up hint only. Do not collect addresses or trust it as
 * identification. One burst may contain hundreds of identical advertisements.
 */
internal class FastInitiation(context: Context, private val onBurst: () -> Unit) : ScanCallback() {
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private var scanner: BluetoothLeScanner? = null
    private val bursts = InvitationBursts()
    private val uuid = ParcelUuid.fromString("0000fe2c-0000-1000-8000-00805f9b34fb")
    private val prefix = byteArrayOf(0xfc.toByte(), 0x12, 0x8e.toByte())

    @SuppressLint("MissingPermission") // Same foreground permission gate as Nearby discovery.
    fun start() {
        try {
            val source = manager?.adapter?.bluetoothLeScanner ?: return
            val filter = ScanFilter.Builder().setServiceData(uuid, prefix).build()
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build()
            scanner = source
            source.startScan(listOf(filter), settings, this)
        } catch (_: SecurityException) {
            scanner = null
        } catch (_: IllegalStateException) {
            scanner = null
        }
    }

    override fun onScanResult(callbackType: Int, result: ScanResult) {
        if (scanner == null) return
        val bytes = result.scanRecord?.getServiceData(uuid) ?: return
        if (bytes.size < prefix.size || prefix.indices.any { bytes[it] != prefix[it] }) return
        if (bursts.detect(SystemClock.elapsedRealtime())) onBurst()
    }

    override fun onScanFailed(errorCode: Int) {
        scanner = null // Connections can still discover over its own transports.
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        val old = scanner ?: return
        scanner = null
        runCatching { old.stopScan(this) }
    }
}
