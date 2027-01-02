package jp.linkserver.yajudrop.transfer.quickshare.independent

import jp.linkserver.yajudrop.transfer.quickshare.*
import jp.linkserver.yajudrop.transfer.TransferEvents
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files

class IndependentTest {
    @Test fun roleChangeAllowsAcceptanceBeforeHostSetupButDefersFileTraffic() = runBlocking {
        val receiver = UpgradeApproval()
        val sender = UpgradeApproval()
        val accept = async(start = CoroutineStart.UNDISPATCHED) { receiver.awaitAccept(peerNeedsAccept = true) }
        assertFalse(accept.isCompleted)
        receiver.roleChange.complete(Unit)
        sender.roleChange.complete(Unit)
        withTimeout(1000) { accept.await() }
        assertFalse(sender.approvedPeer.isCompleted)
        val send = async(start = CoroutineStart.UNDISPATCHED) { sender.approved("abcd") }
        assertEquals("abcd", withTimeout(1000) { sender.approvedPeer.await() })
        assertFalse(send.isCompleted)
        sender.ready.complete(Unit)
        withTimeout(1000) { send.await() }
    }

    @Test fun stockSenderWaitsForSetupEvenAfterRoleChange() = runBlocking {
        val receiver = UpgradeApproval()
        receiver.roleChange.complete(Unit)
        val accept = async(start = CoroutineStart.UNDISPATCHED) { receiver.awaitAccept(peerNeedsAccept = false) }
        assertFalse(accept.isCompleted)
        receiver.ready.complete(Unit)
        withTimeout(1000) { accept.await() }
    }

    @Test fun ordinaryUpgradeWaitsForSetupBeforeAcceptance() = runBlocking {
        val receiver = UpgradeApproval()
        val accept = async(start = CoroutineStart.UNDISPATCHED) { receiver.awaitAccept(peerNeedsAccept = true) }
        assertFalse(accept.isCompleted)
        receiver.ready.complete(Unit)
        withTimeout(1000) {
            accept.await()
            UpgradeApproval().approved("abcd")
        }
    }

    @Test fun handshakeAndBothDirections() = runBlocking {
        ServerSocket(0).use { listener ->
            val peer = async(Dispatchers.IO) {
                listener.accept().use { socket ->
                    socket.soTimeout = 5000
                    handshake(Wire(socket), false)
                }
            }
            val sender = Socket("127.0.0.1", listener.localPort).use {
                it.soTimeout = 5000
                handshake(Wire(it), true)
            }
            val receiver = peer.await()
            assertEquals(sender.pin, receiver.pin)
            assertTrue(sender.pin.matches(Regex("[0-9]{4}")))
            val message = ShareProtocol.key()
            val packet = sender.seal(message)
            val damaged = packet.clone().apply { this[lastIndex]++ }
            assertThrows(IllegalArgumentException::class.java) { receiver.open(damaged) }
            assertArrayEquals(message, receiver.open(packet))
            assertThrows(IllegalArgumentException::class.java) { receiver.open(packet) }
            assertArrayEquals(message, sender.open(receiver.seal(message)))
            assertArrayEquals(message, receiver.open(sender.seal(message)))
            val batch = List(4) { randomBytes(65536) }
            // Reusing an internal buffer must not modify a pending packet.
            val encrypted = batch.map(sender::seal)
            encrypted.forEachIndexed { i, bytes -> assertArrayEquals(batch[i], receiver.open(bytes)) }
        }
    }

    @Test fun sealedFramesUseOneWriteAndReuseOnlyReleasedStorage() {
        val master = randomBytes(32)
        val sender = SecureChannel("0000", master, true)
        val receiver = SecureChannel("0000", master, false)
        val sent = object : ByteArrayOutputStream() {
            var writes = 0
            override fun write(bytes: ByteArray, off: Int, len: Int) {
                writes++
                super.write(bytes, off, len)
            }
        }
        val wire = Wire(ByteArrayInputStream(byteArrayOf()), sent, Wire.LAN) {}
        val file = randomBytes(524288)
        sender.seal(file, wire::writeFrame)
        assertEquals(1, sent.writes)
        val stream = Wire(ByteArrayInputStream(sent.toByteArray()), ByteArrayOutputStream(), Wire.LAN) {}
        val pending = receiver.open(stream.read())
        var spare: ByteArray? = null
        for (size in listOf(1, 15, 16, 17, 65535, 524288, 524288, 0, 1)) {
            val plain = randomBytes(size)
            val decoded = receiver.open(sender.seal(plain), spare)
            if (spare?.size == size) assertSame(spare, decoded)
            assertArrayEquals(plain, decoded)
            assertArrayEquals(file, pending)
            spare = decoded
        }
    }

    @Test fun reusedFileFrameMatchesNestedProtobufAtOffsetBoundaries() {
        val total = 5L shl 30
        val name = "確認.bin"
        val header = proto {
            writeInt64(1, -3)
            writeEnum(2, 2)
            writeInt64(3, total)
            writeString(5, name)
        }
        var previous: ByteArray? = null
        for (offset in listOf(0L, 127L, 128L, 16383L, 16384L, 1L shl 31, total - 7, total)) {
            val data = randomBytes(minOf(65536L, total - offset).toInt())
            val last = offset == total
            val reference = frame(3, proto {
                writeEnum(1, 1)
                writeByteArray(2, header)
                writeByteArray(3, proto {
                    writeInt32(1, if (last) 1 else 0)
                    writeInt64(2, offset)
                    if (data.isNotEmpty()) writeByteArray(3, data)
                })
            })
            val encoded = packet(-3, 2, total, offset, data, last, name, previous)
            if (previous?.size == reference.size) assertSame(previous, encoded)
            assertArrayEquals(reference, encoded)
            val chunk = Chunk(Offline(encoded).body)
            assertEquals(offset, chunk.offset)
            assertEquals(last, chunk.last)
            if (!last) assertSame(encoded, chunk.bytes.buffer)
            previous = encoded
        }
    }

    @Test fun boundedFrames() {
        val wire = Wire(ByteArrayInputStream(byteArrayOf(127, -1, -1, -1)), ByteArrayOutputStream(), Wire.LAN) {}
        assertThrows(IllegalArgumentException::class.java) { wire.read() }
        assertThrows(IllegalArgumentException::class.java) { Fields(byteArrayOf(11, 12)) }
        val buffer = byteArrayOf(10, 2, 8, 1, 8, 2)
        assertEquals(1, Fields(buffer, 4).message(1).int(1))
        assertThrows(IllegalArgumentException::class.java) { Fields(buffer, 3) }
        assertThrows(IllegalArgumentException::class.java) { Fields(buffer, buffer.size + 1) }
        assertThrows(IllegalArgumentException::class.java) { Fields(buffer, -1) }
    }

    @Test fun directChannelSelectionRespectsOwnerAndClientRoles() {
        val supported = setOf(5180, 5200, 5240)
        assertEquals(5240, ownerFrequency(5240, supported, supported))
        assertEquals(5200, ownerFrequency(5240, supported, setOf(5200)))
        assertEquals(5200, ownerFrequency(2412, supported, setOf(5200)))
        assertEquals(5180, ownerFrequency(2412, supported, emptySet()))
        assertNull(ownerFrequency(-1, supported, setOf(5660)))
        assertNull(ownerFrequency(5240, emptySet(), setOf(5660)))
        assertNull(ownerFrequency(5240, null, setOf(2412, 5660)))
        assertNull(ownerFrequency(-1, null, setOf(2412, 2437)))
        assertEquals(5240, ownerFrequency(5240, emptySet(), setOf(2412, 5240)))
        assertEquals(5240, ownerFrequency(5240, null, supported))
        assertNull(ownerFrequency(-1, null, setOf(5660)))
    }

    @Test fun disconnectedOwnerDistinguishesUnavailableAndEmptyChannelReports() {
        val peer = setOf(2412, 5240, 5660)
        assertNull(ownerFrequency(-1, emptySet(), peer))
        assertNull(ownerFrequency(2412, emptySet(), emptySet()))
        assertEquals(0, ownerFrequency(-1, null, peer))
        assertNull(ownerFrequency(-1, setOf(5180, 5660), peer))
        assertEquals(5240, ownerFrequency(5240, emptySet(), peer))
    }

    @Test fun ownerAvoidsRadarChecksThatOutlastTheJoinDeadline() {
        val owner = (5500..5720 step 20).toSet()
        val client = setOf(2412, 5180, 5240, 5260, 5660, 5720)
        assertNull(ownerFrequency(-1, owner, client))
        assertEquals(5240, ownerFrequency(-1, owner, client, peerStation = 5240))
        assertEquals(5180, ownerFrequency(-1, owner + 5180, client, peerStation = 5200))
        assertNull(ownerFrequency(-1, owner, client, peerStation = 5660))
        assertEquals(5180, ownerFrequency(-1, owner + 5180, client))
        assertEquals(5240, ownerFrequency(5660, owner + 5240, client))
        assertNull(ownerFrequency(5260, owner, client))
        assertEquals(5745, ownerFrequency(-1, owner + 5745, client + 5745))
    }

    @Test fun onlyProbeTheUnlistedPeerStationWhenNoCommonFastChannelExists() {
        val owner = (5500..5720 step 20).toSet()
        val peer = setOf(2412, 2462, 5660, 5680, 5700, 5720)
        val preferred = ownerFrequency(-1, owner, peer, peerStation = 5240)
        assertEquals(5240, preferred)
        assertTrue(canOffer5GHz(5240, preferred, peer))
        assertFalse(canOffer5GHz(5180, preferred, peer))
        assertFalse(canOffer5GHz(5240, 0, peer))
        assertFalse(canOffer5GHz(5660, preferred, peer))
        assertNull(ownerFrequency(-1, owner, peer, peerStation = 5660))
        assertNull(ownerFrequency(-1, owner, peer))
    }

    @Test fun roleChangeUsesOnlyRecognizedDirectChannelHints() {
        val metadata = Fields(proto {
            writeByteArray(8, proto {
                writeInt32(1, 2412)
                writeByteArray(1, proto { writeInt32NoTag(5240); writeInt32NoTag(9999) })
            })
        })
        assertEquals(setOf(2412, 5240), metadata.directClientChannels())
        assertTrue(Fields(proto { writeInt32(8, 1) }).directClientChannels().isEmpty())
    }

    @Test fun directChannelHintsAreBoundedAndAllowBothProtobufEncodings() {
        val hints = Fields(proto {
            writeInt32(1, 5180)
            writeByteArray(1, proto { writeInt32NoTag(5200); writeInt32NoTag(5240) })
        })
        assertEquals(listOf(5180, 5200, 5240), hints.repeatedInts(1))
        assertTrue(hints.repeatedInts(8).isEmpty())
        val oversized = Fields(proto { writeByteArray(1, ByteArray(129)) })
        assertThrows(IllegalArgumentException::class.java) { oversized.repeatedInts(1) }
    }

    @Test fun bleUpgradeClosesLogicalSocketBeforeGatt() {
        val packets = mutableListOf<ByteArray>()
        lateinit var stream: BleStream
        lateinit var wire: Wire
        var countAtDisconnect = -1
        stream = BleStream(true, { packet ->
            packets.add(packet)
            stream.sent(true)
            true
        }, { wire = it }, { countAtDisconnect = packets.size })
        stream.request()
        stream.receive(byteArrayOf(0x81.toByte(), 0, 1, 0, 20))
        wire.closeAfterSwitch()
        assertEquals(3, countAtDisconnect)
        val last = packets.last()
        assertArrayEquals(byteArrayOf(0x2c, 0, 0, 0), last.copyOf(4))
        val frame = Fields(last.copyOfRange(4, last.size))
        assertEquals(2, frame.int(1))
        assertArrayEquals(Advertisement.hash, frame.message(3).bytes(1))
        wire.close()
        assertEquals(3, packets.size)
    }

    @Test fun requestPeerGroupAdvertisesDirectClientRole() {
        val channels = setOf(2437, 5240)
        val path = Fields(directPathRequest(channels))
        assertEquals(Wire.DIRECT, path.int(1))
        val request = path.message(10)
        assertEquals(listOf(Wire.DIRECT), request.repeatedInts(1))
        val metadata = request.message(2)
        assertEquals(channels, metadata.directClientChannels())
        assertEquals(1, metadata.int(1))
        assertEquals(1, metadata.message(12).int(2))
        assertEquals(0, metadata.message(12).int(1, 0))
    }

    private fun frames(vararg messages: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val wire = Wire(ByteArrayInputStream(byteArrayOf()), out, Wire.BLE) {}
        messages.forEach(wire::write)
        return out.toByteArray()
    }

    @Test fun l2capDiscoveryCanReadTheRecordWithoutGatt() {
        val info = LinkRoles.advertise(Endpoint.encode("OPPO Pad Mini"), false)
        val slot = Advertisement.slot("abcd", info)
        val extended = Advertisement.withPsm(slot, 151)
        val header = Advertisement.header(slot, 151)
        assertArrayEquals(byteArrayOf(1, 0, -105), extended.takeLast(3).toByteArray())
        assertArrayEquals(byteArrayOf(0, -105), header.takeLast(2).toByteArray())
        assertArrayEquals(info, Advertisement.parse(extended).info)
        assertEquals(1, Advertisement.slots(header))
        val input = frames(byteArrayOf(1, 0, 3, 0, 0, 0),
            byteArrayOf(1, 0, 3) + Advertisement.hash, byteArrayOf(2))
        val out = ByteArrayOutputStream()
        val packets = Wire(ByteArrayInputStream(input), out, Wire.BLE) {}
        assertFalse(Advertisement.negotiate(packets, slot))
        assertArrayEquals(frames(byteArrayOf(22), byteArrayOf(21, 0, slot.size.toByte()) + slot), out.toByteArray())
    }

    @Test fun l2capConnectionUsesBlePacketsWithoutWeaveFragments() {
        val out = ByteArrayOutputStream()
        val packets = Wire(ByteArrayInputStream(frames(byteArrayOf(3))), out, Wire.BLE) {}
        assertTrue(Advertisement.negotiate(packets, byteArrayOf()))
        assertArrayEquals(frames(byteArrayOf(23)), out.toByteArray())
        val intro = ByteArray(3) + proto {
            writeEnum(1, 1)
            writeByteArray(2, proto { writeByteArray(1, Advertisement.hash); writeEnum(2, 2) })
        }
        lateinit var connection: Wire
        BleStream(packets) { connection = it }.use { stream ->
            stream.unpack(intro)
            val message = "test".encodeToByteArray()
            stream.unpack(Advertisement.hash + frames(message))
            assertArrayEquals(message, connection.read())
            out.reset()
            connection.write(message)
            assertArrayEquals(frames(Advertisement.hash + frames(message)), out.toByteArray())
        }
    }

    @Test fun malformedL2capQueriesCannotStartTransfers() {
        for (bad in listOf(byteArrayOf(3, 0), byteArrayOf(1, 0, 4), byteArrayOf(21))) {
            val packets = Wire(ByteArrayInputStream(frames(bad)), ByteArrayOutputStream(), Wire.BLE) {}
            assertThrows(IllegalArgumentException::class.java) { Advertisement.negotiate(packets, byteArrayOf()) }
        }
    }

    @Test fun advertisements() {
        val info = Endpoint.encode("テスト端末")
        val bytes = Advertisement.slot("abcd", info)
        val header = Advertisement.header(bytes)
        assertTrue(Advertisement.matches(header))
        assertEquals(1, Advertisement.slots(header))
        val multi = header.clone().apply { this[0] = 0x55 }
        assertEquals(5, Advertisement.slots(Advertisement.encode(multi).toByteArray()))
        assertEquals(0, Advertisement.slots(multi.apply { this[0] = 0x50 }))
        assertTrue(Advertisement.Identity("abcd", info, null).publicPeer())
        val marked = LinkRoles.advertise(info, false)
        assertTrue(Advertisement.Identity("abcd", marked, null).publicPeer())
        assertFalse(Advertisement.Identity("abcd", LinkRoles.callback(marked), null).publicPeer())
        assertTrue(Advertisement.matches(Advertisement.encode(header).toByteArray()))
        assertFalse(Advertisement.matches(ByteArray(17)))
        val decoded = Advertisement.parse(bytes)
        assertEquals("abcd", decoded.id)
        assertArrayEquals(info, decoded.info)
        assertEquals("abcd", Advertisement.id(Advertisement.decode(Advertisement.name("abcd"))))
        bytes[1]++
        assertThrows(IllegalArgumentException::class.java) { Advertisement.parse(bytes) }
    }

    @Test fun classicAdvertisementRequiresCompleteName() {
        val info = Endpoint.encode("送信先")
        val prefix = byteArrayOf(0x23) + "af67".toByteArray() + Advertisement.hash +
            ByteArray(7) + info.size.toByte()
        val target = Advertisement.classic(Advertisement.encode(prefix + info))
        assertEquals("af67", target.id)
        assertArrayEquals(info, target.info)
        assertThrows(IllegalArgumentException::class.java) { Advertisement.classic(Advertisement.encode(prefix)) }
        assertThrows(IllegalArgumentException::class.java) { Advertisement.classic(Advertisement.name("af67")) }
    }

    private fun chunk(id: Long, offset: Long, size: Long, bytes: ByteArray, last: Boolean, type: Int = 2) =
        Chunk(Offline(packet(id, type, size, offset, bytes, last)).body)

    @Test fun controlsRequireTerminatorAndContiguousOffsets() {
        val bytes = ShareProtocol.cancel()
        val size = bytes.size.toLong()
        val controls = Controls()
        assertNull(controls.accept(chunk(1, 0, size, bytes, false, 1)))
        assertThrows(IllegalArgumentException::class.java) { controls.accept(chunk(1, 0, size, bytes, false, 1)) }
        val payload = controls.accept(chunk(1, size, size, byteArrayOf(), true, 1))
        assertEquals(ShareFrame.Cancel, ShareProtocol.decode(checkNotNull(payload)))
    }

    @Test fun progressReportsFirstChangeAndCompletion() {
        val reports = mutableListOf<Long>()
        var time = 0L
        val progress = RadioProgress(object : TransferEvents {
            override fun bytes(done: Long, total: Long, highBandwidth: Boolean?) { reports += done }
            override fun preset(id: String) = Unit
            override suspend fun confirm(alias: String, digits: String) = false
        }) { time }
        progress.bytes(0, 100, false)
        progress.bytes(1, 100, false)
        progress.bytes(2, 100, false)
        progress.bytes(3, 100, true)
        time += 71_000_000
        progress.bytes(4, 100, true)
        progress.bytes(5, 100, true)
        progress.bytes(100, 100, true)
        assertEquals(listOf(0L, 1L, 3L, 4L, 100L), reports)
    }

    @Test fun payloadBoundaries() {
        for (length in listOf(1, 127, 128, 16383, 16384, 65536, 524288)) {
            val bytes = randomBytes(length)
            val offset = (1L shl 32) + 1
            val result = chunk(Long.MIN_VALUE, offset, offset + length, bytes, false)
            val body = result.bytes
            assertArrayEquals(bytes, body.buffer.copyOfRange(body.start, body.start + body.size))
            assertEquals(offset, result.offset)
            assertEquals(Long.MIN_VALUE, result.id)
        }
        assertThrows(IllegalArgumentException::class.java) { Fields(byteArrayOf(10, 4, 0)) }
    }

    @Test fun orderedFilesAndEmptyPayload() {
        val dir = Files.createTempDirectory("nearby").toFile()
        try {
            val intro = ShareFrame.Introduction(listOf(
                ShareFile(-7, "first", 3, "text/plain"), ShareFile(5, "empty", 0, "text/plain")))
            val files = ReceivingFiles(intro, dir, object : TransferEvents {
                override fun bytes(done: Long, total: Long, highBandwidth: Boolean?) = Unit
                override fun preset(id: String) = Unit
                override suspend fun confirm(alias: String, digits: String) = false
            })
            assertThrows(IllegalArgumentException::class.java) { files.accept(chunk(-7, 1, 3, byteArrayOf(2), false), true) }
            files.accept(chunk(-7, 0, 3, byteArrayOf(1), false), true)
            files.accept(chunk(5, 0, 0, byteArrayOf(), true), true)
            assertFalse(files.complete)
            files.accept(chunk(-7, 1, 3, byteArrayOf(2, 3), true), true)
            assertTrue(files.complete)
            val result = files.result()
            assertEquals(listOf("first", "empty"), result.map { it.entry.name })
            assertArrayEquals(sha256(byteArrayOf(1, 2, 3)), result.first().entry.sha256)
            assertEquals(0L, result.last().file.length())
        } finally {
            dir.deleteRecursively()
        }
    }
}
