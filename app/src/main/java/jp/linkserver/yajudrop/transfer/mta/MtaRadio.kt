@file:Suppress("DEPRECATION")
@file:android.annotation.SuppressLint("MissingPermission")

package jp.linkserver.yajudrop.transfer.mta

import android.bluetooth.*
import android.bluetooth.le.*
import android.os.ParcelUuid
import android.content.Context
import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.IOException
import java.security.*
import java.security.spec.X509EncodedKeySpec
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.*
import javax.crypto.spec.*

private fun uuid(code: String) = UUID.fromString("0000$code-0000-1000-8000-00805f9b34fb")
private val beacon by lazy { ParcelUuid.fromString("00003331-0000-1000-8000-008123456789") }
private val service = uuid("9955")
private val status = uuid("9954")
private val config = uuid("9953")
private val marker = "YJTD".encodeToByteArray()

internal class MtaKeys {
    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    val publicKey = Base64.getEncoder().encodeToString(pair.public.encoded)

    // MTA v1 encrypts each JSON field separately with this fixed initial counter.
    fun transform(data: JSONObject, remote: String, encrypt: Boolean) {
        val peer = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(remote)))
        val shared = KeyAgreement.getInstance("ECDH").run {
            init(pair.private)
            doPhase(peer, true)
            generateSecret()
        }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(shared, "AES"), IvParameterSpec("0102030405060708".encodeToByteArray()))
        for (field in listOf("ssid", "psk", "mac")) {
            val raw = data.getString(field)
            data.put(field, if (encrypt) Base64.getEncoder().encodeToString(cipher.doFinal(raw.encodeToByteArray()))
                else cipher.doFinal(Base64.getDecoder().decode(raw)).decodeToString(throwOnInvalidSequence = true))
        }
    }
}

internal fun beaconName(bytes: ByteArray): String? {
    if (bytes.size != 27 || bytes.copyOfRange(0, 4).contentEquals(marker)) return null
    return bytes.decodeToString(10, 26).substringBefore('\u0000').displayName().takeIf { it.isNotBlank() }
}

internal class MtaRadio(private val context: Context, private val alias: String,
    private val found: (Peer) -> Unit, private val failure: () -> Unit, private val invite: (JSONObject) -> Unit) {
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val adapter get() = manager.adapter
    private val keys = MtaKeys()
    private val id = SecureRandom().generateSeed(2)
    val senderId = id.joinToString("") { "%02x".format(it) }
    private val advertising = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) = failure()
    }
    private val scanner = object : ScanCallback() {
        override fun onScanFailed(errorCode: Int) = failure()
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val data = result.scanRecord?.serviceData?.values?.firstOrNull { it.size == 27 } ?: return
            val name = beaconName(data) ?: return
            found(Peer(Route.MTA, name, result.device.address))
        }
    }
    fun scan() {
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        checkNotNull(adapter.bluetoothLeScanner).startScan(listOf(ScanFilter.Builder().setServiceUuid(beacon).build()), settings, scanner)
    }
    fun stopScan() { adapter.bluetoothLeScanner?.stopScan(scanner) }

    private var server: BluetoothGattServer? = null
    private val added = CompletableDeferred<Unit>()
    private val response = JSONObject().put("state", 0).put("mac", "02:00:00:00:00:00")
        .put("key", keys.publicKey).toString().encodeToByteArray()
    private val writes = ConcurrentHashMap<BluetoothDevice, ByteArray>()
    private fun accept(bytes: ByteArray): Boolean = try {
        val obj = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
        if (!obj.isNull("key")) keys.transform(obj, obj.getString("key"), false)
        require(obj.getString("ssid").startsWith("DIRECT-") && obj.getString("psk").length in 8..63)
        require(obj.getInt("port") in 1024..65535)
        invite(obj)
        true
    } catch (_: Exception) { false }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(code: Int, s: BluetoothGattService) {
            if (code == 0) added.complete(Unit) else added.completeExceptionally(IOException())
        }
        override fun onConnectionStateChange(device: BluetoothDevice, code: Int, state: Int) {
            if (state == 0) writes.remove(device)
        }
        override fun onCharacteristicReadRequest(d: BluetoothDevice, req: Int, offset: Int, c: BluetoothGattCharacteristic) {
            val ok = c.uuid == status && offset in 0..response.size
            server?.sendResponse(d, req, if (ok) 0 else 6, offset, if (ok) response.copyOfRange(offset, response.size) else null)
        }
        override fun onCharacteristicWriteRequest(d: BluetoothDevice, req: Int, c: BluetoothGattCharacteristic,
            prepared: Boolean, reply: Boolean, offset: Int, bytes: ByteArray) {
            val previous = writes.remove(d) ?: byteArrayOf()
            val ok = c.uuid == config && offset == previous.size && previous.size + bytes.size <= 2048 &&
                if (prepared) { writes[d] = previous + bytes; true } else accept(previous + bytes)
            if (reply) server?.sendResponse(d, req, if (ok) 0 else 6, offset, if (prepared) bytes else null)
        }
        override fun onExecuteWrite(d: BluetoothDevice, req: Int, execute: Boolean) {
            val bytes = writes.remove(d)
            server?.sendResponse(d, req, if (!execute || bytes != null && accept(bytes)) 0 else 6, 0, null)
        }
    }

    suspend fun advertise() {
        val gatt = checkNotNull(manager.openGattServer(context, callback))
        server = gatt
        check(gatt.addService(BluetoothGattService(service, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
            addCharacteristic(BluetoothGattCharacteristic(status, 10, 17))
            addCharacteristic(BluetoothGattCharacteristic(config, 12, 16))
        }))
        withTimeout(5000) { added.await() }
        val data = ByteArray(27)
        marker.copyInto(data)
        id.copyInto(data, 8)
        var short = alias
        while (short.encodeToByteArray().size > 15) short = short.dropLast(1)
        short.encodeToByteArray().copyInto(data, 10)
        data[26] = 1
        checkNotNull(adapter.bluetoothLeAdvertiser).startAdvertising(
            AdvertiseSettings.Builder().setConnectable(true).setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY).build(),
            AdvertiseData.Builder().addServiceUuid(beacon).addServiceData(ParcelUuid(uuid("01ff")), id.copyOf(6)).build(),
            AdvertiseData.Builder().addServiceData(ParcelUuid(uuid("ffff")), data).build(), advertising)
    }
    fun stop() {
        server?.close()
        server = null
        adapter.bluetoothLeAdvertiser?.stopAdvertising(advertising)
    }

    suspend fun offer(peer: Peer, data: JSONObject) {
        // Retry a stalled connection only before the invitation could reach the receiver.
        var submitted = false
        repeat(2) { attempt ->
            try {
                withTimeout(8000) { exchange(peer, data) { submitted = true } }
                return
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (submitted || attempt != 0 || (e !is IOException && e !is TimeoutCancellationException) || e is Busy)
                    throw e
                delay(250)
            }
        }
    }

    private suspend fun exchange(peer: Peer, data: JSONObject, submitting: () -> Unit) {
        val connected = CompletableDeferred<Unit>()
        val mtu = CompletableDeferred<Unit>()
        val services = CompletableDeferred<Unit>()
        val read = CompletableDeferred<ByteArray>()
        val sent = CompletableDeferred<Unit>()
        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, code: Int, state: Int) {
                if (state == BluetoothProfile.STATE_CONNECTED) connected.complete(Unit)
                else if (state == BluetoothProfile.STATE_DISCONNECTED)
                    listOf(connected, mtu, services, read, sent).forEach { it.completeExceptionally(IOException("MTA disconnected")) }
            }
            override fun onMtuChanged(g: BluetoothGatt, size: Int, code: Int) { mtu.complete(Unit) }
            override fun onServicesDiscovered(g: BluetoothGatt, code: Int) { services.complete(Unit) }
            override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, code: Int) {
                if (code == 0) read.complete(c.value) else read.completeExceptionally(IOException("MTA read $code"))
            }
            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, code: Int) {
                if (code == 0) sent.complete(Unit) else sent.completeExceptionally(IOException("MTA write $code"))
            }
        }
        val gatt = adapter.getRemoteDevice(peer.address).connectGatt(context, false, cb, BluetoothDevice.TRANSPORT_LE)
        try {
            connected.await()
            if (gatt.requestMtu(512)) mtu.await()
            check(gatt.discoverServices())
            services.await()
            val remote = gatt.getService(service) ?: throw LinkUnavailable()
            check(gatt.readCharacteristic(remote.getCharacteristic(status)))
            val info = JSONObject(read.await().decodeToString())
            if (info.optInt("state") != 0) throw Busy()
            if (!info.isNull("key") && info.optString("key").isNotEmpty()) {
                keys.transform(data, info.getString("key"), true)
                data.put("key", keys.publicKey)
            }
            val write = remote.getCharacteristic(config)
            write.value = data.toString().encodeToByteArray()
            submitting()
            check(gatt.writeCharacteristic(write))
            sent.await()
        } finally { gatt.close() }
    }
}
