package jp.linkserver.yajudrop.transfer.quickshare

import jp.linkserver.yajudrop.container.MAX_CONTENT
import jp.linkserver.yajudrop.container.MAX_FILES
import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import kotlin.random.Random

class ShareProtocolTest {
    private fun hex(value: String) = value.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun bundleNamesAreBoundedAndNeverSentToStock() {
        val names = listOf("同じ.txt", "同じ.txt", "YajuDrop-01234567.png", "😀.txt")
        val file = ShareFile(5, "YajuDrop-abcdef12.png", 500L, "image/png")
        val payload = Outgoing(java.io.File("unused"), file.name, originalNames = names)
        val stock = quickPeer("A", "id", "")
        assertTrue(ShareProtocol.preview(stock, payload).isEmpty())
        val data = ShareProtocol.preview(stock.copy(quickTarget = "target"), payload)
        val packet = ShareProtocol.introduction(listOf(file), preview = data)
        val intro = ShareProtocol.decode(packet) as ShareFrame.Introduction
        assertEquals(names, intro.originalNames)
        assertEquals(listOf(file), intro.files)
        assertTrue(payload.namePreview(5).isEmpty())
        for (bad in listOf("../file", "a\n\nb", "a".repeat(4097), "a\n".repeat(MAX_FILES) + "a")) {
            assertThrows(IllegalArgumentException::class.java) { parseNames(bad) }
        }
    }

    @Test fun publicEndpointUsesUtf8ByteCountAndNeverDisplaysHiddenPeers() {
        val alias = "スマホ🌍"
        val raw = Endpoint.encode(alias)
        assertEquals(0x22, raw[0].toInt())
        assertEquals(13, raw[17].toInt())
        assertEquals(alias, Endpoint.name(raw + byteArrayOf(1, 2, 3)))
        assertFalse(raw.contentEquals(Endpoint.encode(alias)))
        assertNull(Endpoint.name(raw.copyOf(raw.lastIndex)))
        assertNull(Endpoint.name(raw.copyOf().also { it[0] = 0x32 }))
        assertNull(Endpoint.name(raw.copyOf().also { it[0] = 0x42 }))
        assertNull(Endpoint.name(raw.copyOf().also { it[18] = -1 }))
        assertNull(Endpoint.name(ByteArray(17)))
        assertEquals("あ".repeat(32), Endpoint.name(Endpoint.encode("あ".repeat(50))))
    }

    @Test fun pinUsesSignedOctetsAndIncludesLeadingZeros() {
        assertEquals("1834", Endpoint.pin(hex("00017f80ff025e8803f6")))
        assertEquals("0031", Endpoint.pin(byteArrayOf(0, 1)))
        assertEquals("0128", Endpoint.pin(byteArrayOf(-128)))
        assertThrows(IllegalArgumentException::class.java) { Endpoint.pin(byteArrayOf()) }
    }

    @Test fun sharedFrameAndConsentVectors() {
        assertTrue(ShareProtocol.decode(ShareProtocol.key()) is ShareFrame.Key)
        assertFalse(ShareProtocol.key().contentEquals(ShareProtocol.key()))
        assertArrayEquals(hex("0801 1208 0804 2a04 0803 1001"), ShareProtocol.unpaired())
        assertEquals(ShareFrame.Unpaired, ShareProtocol.decode(hex("0801 1206 0804 2a02 0803")))
        assertThrows(PeerChanged::class.java) { ShareProtocol.decode(hex("0801 1206 0804 2a02 0802")) }
        assertArrayEquals(hex("0801 1206 0802 1a02 0801"), ShareProtocol.response(ShareProtocol.ACCEPT))
        assertEquals(ShareFrame.Response(2), ShareProtocol.decode(hex("0801 1206 0802 1a02 0802")))
        assertArrayEquals(hex("0801 1202 0806"), ShareProtocol.cancel())
        assertEquals(ShareFrame.Cancel, ShareProtocol.decode(hex("0801 1202 0806 2801")))
        assertArrayEquals(hex("0801 120b 0807 3a07 0d00000000 1001"), ShareProtocol.startTransfer())
        assertEquals(ShareFrame.Other, ShareProtocol.decode(ShareProtocol.startTransfer()))
    }

    @Test fun fileOfferHasIndependentIdsAnd64BitSizes() {
        val file = ShareFile(Long.MIN_VALUE, "表紙🐈.png", 7L shl 30, "image/png")
        val encoded = ShareProtocol.introduction(file)
        assertEquals(ShareFrame.Introduction(listOf(file)), ShareProtocol.decode(encoded))
        assertArrayEquals(hex("3001 4001"), encoded.takeLast(4).toByteArray())
        val files = ShareProtocol.decode(hex("0801 1216 0801 1212 0a07 0a0141 1801 2000 0a07 0a0141 1802 2005"))
            as ShareFrame.Introduction
        assertEquals(5L, files.size)
        assertEquals(listOf(1L, 2L), files.files.map { it.payloadId })
        assertEquals("application/octet-stream", files.files[0].mime)
    }

    @Test fun senderDecisionMayPrecedeAnOfferButNeverSubstitutesForIt() {
        val intro = ShareFrame.Introduction(listOf(ShareFile(7, "文書", 50, "application/octet-stream")))
        val accept = ShareFrame.Response(ShareProtocol.ACCEPT)
        fun offer(vararg frames: ShareFrame) = runBlocking {
            val sequence = frames.iterator()
            ShareProtocol.readIntroduction { sequence.next() }
        }
        assertSame(intro, offer(intro, accept))
        assertSame(intro, offer(accept, intro))
        assertThrows(UnsupportedShare::class.java) { offer(accept, accept, intro) }
        assertThrows(UnsupportedShare::class.java) { offer(ShareFrame.Response(ShareProtocol.REJECT), intro) }
        assertThrows(UnsupportedShare::class.java) { offer(accept, ShareFrame.Cancel) }
        assertThrows(UnsupportedShare::class.java) { offer(ShareFrame.Key, intro) }
    }

    @Test fun textMetadataAndMultipleOriginalFiles() {
        val text = ShareFile(-145L, "message.txt", 12, "text/plain")
        val encoded = ShareProtocol.introduction(listOf(text), "メッセージ")
        val decoded = ShareProtocol.decode(encoded, "メッセージ.txt") as ShareFrame.Introduction
        assertEquals("メッセージ.txt", decoded.files.single().name)
        assertTrue(decoded.text)
        assertEquals(text.payloadId, decoded.files.single().payloadId)
        assertEquals(12L, decoded.size)
        val files = listOf(text, ShareFile(111, "写真.jpg", 7000, "image/jpeg"))
        assertEquals(ShareFrame.Introduction(files), ShareProtocol.decode(ShareProtocol.introduction(files)))
    }

    @Test fun unsupportedOffersCanBeDeclinedEvenAfterAnEarlySenderDecision() {
        val accept = ShareFrame.Response(ShareProtocol.ACCEPT)
        for (body in listOf("1200", "2200", "2a00", "3a00", "4002", "5801", "6001")) {
            val decoded = ShareProtocol.decode(hex("0801 1206 0801 1202 $body"))
            assertSame(ShareFrame.UnsupportedOffer, decoded)
            for (sequence in listOf(listOf(decoded), listOf(accept, decoded))) {
                val frames = sequence.iterator()
                assertThrows(UnsupportedShare::class.java) {
                    runBlocking { ShareProtocol.readIntroduction { frames.next() } }
                }
                assertFalse(frames.hasNext())
            }
        }
        // A valid file plus an unsupported attachment cannot become a partial offer.
        val mixed = hex("0801 120f 0801 120b 0a07 0a0141 1801 2000 1200")
        assertSame(ShareFrame.UnsupportedOffer, ShareProtocol.decode(mixed))
        assertArrayEquals(hex("0801 1206 0802 1a02 0804"), ShareProtocol.response(ShareProtocol.UNSUPPORTED))
    }

    @Test fun invalidAndUnsupportedFramesCannotSignalAcceptance() {
        val reject = listOf("0801 1206 0801 1a02 0801", "0802 1202 0806", "0801 1208 0802 1a04 0802 0801",
            "0801 1202 0806 0801", "0801 1202 0802", "0801 1204 0803 2200", "0801 1202 0806 0b0c",
            "0801 1208 0802 1a02 0801 3a00", "0801 1208 0802 4200 1a02 0801", "0801 1204 0806 3a00",
            "0801 1216 0801 1212 0a07 0a0141 1801 2000 0a07 0a0142 1801 2005")
        for (value in reject) {
            assertThrows(value, IllegalArgumentException::class.java) { ShareProtocol.decode(hex(value)) }
        }
        assertThrows(IOException::class.java) { ShareProtocol.decode(hex("0801 12ffffffff07")) }
        assertThrows(IllegalArgumentException::class.java) { ShareProtocol.decode(ByteArray(32 * 1024 + 1)) }
        val frame = ShareProtocol.introduction(ShareFile(-7, "a", 1234L, "image/png"))
        for (end in frame.indices) {
            assertThrows(Exception::class.java) { ShareProtocol.decode(frame.copyOf(end)) }
        }
    }

    @Test fun onlySafeFilesBecomeOffers() {
        fun file(id: Long, name: String = "a", size: Long = 1L) = ShareFile(id, name, size, "image/png")
        for (name in listOf("", "..", ".", "a/b", "f\\e", "\u0000", "a".repeat(4097))) {
            assertThrows(IllegalArgumentException::class.java) { file(1, name) }
        }
        assertThrows(IllegalArgumentException::class.java) { file(1, size = -1) }
        assertThrows(IllegalArgumentException::class.java) {
            ShareFrame.Introduction(listOf(file(1, size = MAX_CONTENT), file(2)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ShareFrame.Introduction(List(MAX_FILES + 1) { file(it.toLong()) })
        }
    }

    @Test fun malformedDataDoesNotCrashOrAllocateFromUntrustedLengths() {
        val random = Random(10)
        repeat(1000) {
            val bytes = random.nextBytes(random.nextInt(1, 250))
            try {
                ShareProtocol.decode(bytes)
            } catch (_: IOException) {
            } catch (_: IllegalArgumentException) {
            }
        }
    }
}
