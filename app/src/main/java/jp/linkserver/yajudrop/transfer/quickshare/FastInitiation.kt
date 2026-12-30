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
internal class FastInitiation(
    context: Context,
    private val local: ByteArray,
    private val direct: Boolean,
    private val onInvite: (ByteArray) -> Unit,
    private val onBurst: () -> Unit,
) : ScanCallback() {
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private var scanner: BluetoothLeScanner? = null
    private val bursts = InvitationBursts()
    private val uuid = ParcelUuid.fromString("0000fe2c-0000-1000-8000-00805f9b34fb")
    private val roleUuid = ParcelUuid.fromString(
        if (direct) "02e17ee0-12fa-4f58-8160-91a8b18eb4ce" else "b5302e45-db75-4d87-9d53-b277c0e01b45"
    )
    private var invitation: AdvertiseCallback? = null
    private var advertiser: BluetoothLeAdvertiser? = null

    /** Silent wake-up during discovery, or a targeted role hint during connection. */
    @SuppressLint("MissingPermission")
    fun signal(hint: ByteArray? = null, unavailable: () -> Unit = {}) {
        if (invitation != null) return
        try {
            val sender = manager?.adapter?.bluetoothLeAdvertiser ?: return unavailable()
            val mode = if (hint == null) AdvertiseSettings.ADVERTISE_MODE_BALANCED
                else AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
            val options = AdvertiseSettings.Builder()
                .setAdvertiseMode(mode)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_LOW)
                .setConnectable(false).setTimeout(8_000).build()
            val data = AdvertiseData.Builder().apply {
                if (hint == null) addServiceData(uuid, FastInitBeacon.silent())
                else addServiceData(roleUuid, hint)
            }.build()
            val callback = object : AdvertiseCallback() {
                override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                    // The user can leave this screen while registration is in flight.
                    if (invitation !== this) runCatching { sender.stopAdvertising(this) }
                }

                override fun onStartFailure(errorCode: Int) {
                    if (invitation === this) {
                        invitation = null
                        advertiser = null
                        unavailable()
                    }
                }
            }
            advertiser = sender
            invitation = callback
            sender.startAdvertising(options, data, callback)
        } catch (_: RuntimeException) {
            // Some chipsets have no spare advertising slot. Connections still scans.
            stopSignal()
            unavailable()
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
            val filters = mutableListOf<ScanFilter>()
            filters += filter
            if (LinkRoles.isClient(local)) {
                filters += ScanFilter.Builder().setServiceData(roleUuid, LinkRoles.id(local)).build()
            }
            source.startScan(filters, settings, this)
        } catch (_: SecurityException) {
            scanner = null
        } catch (_: IllegalStateException) {
            scanner = null
        }
    }

    override fun onScanResult(callbackType: Int, result: ScanResult) {
        if (scanner == null) return
        val record = result.scanRecord ?: return
        record.getServiceData(roleUuid)?.let { hint ->
            LinkRoles.sender(local, hint)?.let(onInvite)
            return
        }
        val bytes = record.getServiceData(uuid) ?: return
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
