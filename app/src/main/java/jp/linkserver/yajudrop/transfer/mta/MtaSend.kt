package jp.linkserver.yajudrop.transfer.mta

import android.content.Context
import jp.linkserver.yajudrop.transfer.*
import jp.linkserver.yajudrop.transfer.lan.PeerTrust
import jp.linkserver.yajudrop.transfer.lan.androidIdentity
import jp.linkserver.yajudrop.transfer.quickshare.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.*
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

internal suspend fun <T> Closeable.during(block: suspend () -> T): T = coroutineScope {
    val watcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { runCatching { close() } }
    }
    try { block() } finally { watcher.cancel() }
}

internal fun Outgoing.archive(stream: OutputStream, progress: (Long) -> Unit) {
    val buffer = ByteArray(256 * 1024)
    ZipOutputStream(stream).use { zip ->
        zip.setLevel(0)
        var done = 0L
        fun append(index: Int, name: String, source: File) {
            zip.putNextEntry(ZipEntry("$index/$name"))
            source.inputStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n == -1) break
                    zip.write(buffer, 0, n)
                    done += n
                    progress(done)
                }
            }
            zip.closeEntry()
        }
        if (originals.isEmpty()) append(0, name, file)
        else originals.forEachIndexed { i, part -> append(i, part.entry.name, part.file) }
        check(done == encodedSize)
    }
}

internal suspend fun Context.sendMta(radio: MtaRadio, alias: String, peer: Peer,
    payload: Outgoing, events: TransferEvents) = withContext(Dispatchers.IO) {
    val name = "DIRECT-" + UUID.randomUUID().toString().take(12)
    val password = UUID.randomUUID().toString().take(20)
    val task = Random.nextInt(1, Int.MAX_VALUE).toString()
    val meta = JSONObject().put("id", task).put("taskId", task).put("senderId", radio.senderId)
        .put("senderName", alias).put("fileName", payload.name)
        .put("mimeType", payload.originals.firstOrNull()?.entry?.mime ?: "image/png")
        .put("fileCount", payload.originals.size.coerceAtLeast(1)).put("totalSize", payload.encodedSize)
    val factory = androidIdentity().context(PeerTrust()).serverSocketFactory
    suspend fun serve(group: DirectGroup) {
        factory.createServerSocket(0, 2, group.local).use { listener ->
            listener.during {
                listener.soTimeout = 30000
                val mac = mtaAddress()
                linkTrace { "MTA P2P address available=${mac != null}" }
                val offer = JSONObject().put("id", radio.senderId).put("ssid", name).put("psk", password)
                    .put("frequency", group.frequency).put("freq", group.frequency).put("port", listener.localPort)
                    .put("mac", mac ?: "02:00:00:00:00:00")
                radio.offer(peer, offer)
                linkTrace { "MTA invitation sent" }
                listener.accept().use { control ->
                    control.during {
                        control.soTimeout = 15000
                        val wire = MtaWire(control)
                        wire.upgrade()
                        wire.send("""action:0:versionNegotiation?{"version":1,"versions":[1]}""")
                        val ack = wire.next()
                        require(ack.kind == "ack" && ack.name.equals("versionNegotiation", true))
                        if (!events.confirm(peer.alias, "")) throw Rejected()
                        wire.send("action:1:sendRequest?$meta")
                        control.soTimeout = 0
                        listener.soTimeout = TRANSFER_IDLE_MS.toInt()
                        val status = async(Dispatchers.IO) {
                            while (true) {
                                val msg = wire.next()
                                if (msg.name.equals("status", true)) {
                                    wire.send("ack:${msg.id}:${msg.name}")
                                    when (msg.body.optInt("type")) {
                                        1 -> break
                                        3 -> if (msg.body.optString("reason") == "user refuse") throw Rejected() else throw TransferStopped()
                                        else -> throw TransferStopped()
                                    }
                                }
                            }
                        }
                        payload.afterApproval()
                        listener.accept().use { data ->
                            require(data.inetAddress == control.inetAddress)
                            data.during {
                                data.soTimeout = 10000
                                val download = MtaWire(data)
                                download.download(task)
                                events.link(TransferLink(TransferMedium.DIRECT, group.frequency, false, true))
                                events.bytes(0, payload.encodedSize, true)
                                bulkWifiLock(payload.encodedSize).use {
                                    payload.archive(download.output) { events.bytes(it, payload.encodedSize, true) }
                                }
                            }
                        }
                        withTimeout(30000) { status.await() }
                    }
                }
            }
        }
    }
    // Only retry group creation. After inviting the peer, never send a second request.
    var ready = false
    try {
        @Suppress("DEPRECATION")
        val station = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java).connectionInfo.frequency
        val preferred = station.takeIf { DirectChannels.fast5GHz(it) } ?: 5180
        withDirectGroup(name, password, true, frequency = preferred) {
            ready = true
            serve(it)
        }
    } catch (e: IOException) {
        if (ready) throw e
        // Some radios reserve the low 5 GHz channels for coexistence. Android
        // decides whether this upper DFS channel is available for a local group.
        try {
            withDirectGroup(name, password, true, frequency = 5660, retryBand = false, opportunistic = true) {
                ready = true
                serve(it)
            }
        } catch (e: IOException) {
            if (ready) throw e
            withDirectGroup(name, password, true, fallback = true, block = ::serve)
        }
    }
}
