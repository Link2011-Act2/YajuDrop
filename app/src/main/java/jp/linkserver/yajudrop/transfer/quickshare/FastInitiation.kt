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
    private var invitation: AdvertiseCallback? = null
    private var advertiser: BluetoothLeAdvertiser? = null

    /** Only while searching from the send screen. Let a receiver re-announce its
     * endpoint if the stock service owns Bluetooth. Never request a user alert. */
    @SuppressLint("MissingPermission")
    fun signal() {
        if (invitation != null) return
        try {
            val sender = manager?.adapter?.bluetoothLeAdvertiser ?: return
            val options = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_LOW)
                .setConnectable(false).setTimeout(8_000).build()
            val data = AdvertiseData.Builder().addServiceData(uuid, FastInitBeacon.silent()).build()
            val callback = object : AdvertiseCallback() {
                override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                    // The user can leave this screen while registration is in flight.
                    if (invitation !== this) runCatching { sender.stopAdvertising(this) }
                }

                override fun onStartFailure(errorCode: Int) {
                    if (invitation === this) {
                        invitation = null
                        advertiser = null
                    }
                }
            }
            advertiser = sender
            invitation = callback
            sender.startAdvertising(options, data, callback)
        } catch (_: RuntimeException) {
            // Some chipsets have no spare advertising slot. Connections still scans.
            stopSignal()
        }
    }

    @SuppressLint("MissingPermission")
    fun stopSignal() {
        val callback = invitation ?: return
        invitation = null
        val sender = advertiser
        advertiser = null
        runCatching { sender?.stopAdvertising(callback) }
    }

    @SuppressLint("MissingPermission") // Same foreground permission gate as Nearby discovery.
    fun start() {
        try {
            val source = manager?.adapter?.bluetoothLeScanner ?: return
            val filter = ScanFilter.Builder().setServiceData(uuid, FastInitBeacon.model).build()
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
        if (!FastInitBeacon.matches(bytes)) return
        if (bursts.detect(SystemClock.elapsedRealtime())) onBurst()
    }

    override fun onScanFailed(errorCode: Int) {
        scanner = null // Connections can still discover over its own transports.
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        stopSignal()
        val old = scanner ?: return
        scanner = null
        runCatching { old.stopScan(this) }
    }
}
