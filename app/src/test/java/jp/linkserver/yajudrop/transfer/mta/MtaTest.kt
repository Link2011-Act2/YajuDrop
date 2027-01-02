package jp.linkserver.yajudrop.transfer.mta

import jp.linkserver.yajudrop.container.stage
import jp.linkserver.yajudrop.transfer.Outgoing
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream

class MtaTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun discoveryIgnoresOwnBeacon() {
        val data = ByteArray(27)
        "OPPO".encodeToByteArray().copyInto(data, 10)
        assertEquals("OPPO", beaconName(data))
        "YJTD".encodeToByteArray().copyInto(data)
        assertNull(beaconName(data))
        assertNull(beaconName(data.copyOf(26)))
    }

    @Test fun credentialsAreInteroperableBetweenIndependentKeys() {
        val a = MtaKeys()
        val b = MtaKeys()
        val invite = JSONObject().put("ssid", "DIRECT-Test").put("psk", "example-pass").put("mac", "02:00:00:00:00:00")
        a.transform(invite, b.publicKey, true)
        assertNotEquals("DIRECT-Test", invite.getString("ssid"))
        b.transform(invite, a.publicKey, false)
        assertEquals("DIRECT-Test", invite.getString("ssid"))
        assertEquals("example-pass", invite.getString("psk"))
        assertEquals("02:00:00:00:00:00", invite.getString("mac"))
    }

    @Test fun controlFrames() {
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", acceptKey("dGhlIHNhbXBsZSBub25jZQ=="))
        assertEquals("a:b?", Message.parse("""action:1:sendRequest?{"senderName":"a:b?"}""").body.getString("senderName"))
        assertEquals("status", Message.parse("ack:99:status").name)
    }

    @Test fun archiveKeepsOrderAndBounds() {
        val parts = listOf(ByteArray(0), ByteArray(300000) { it.toByte() }, "日本語".encodeToByteArray()).map {
            it.inputStream().stage(temp.newFile(), "同名.bin", "application/octet-stream")
        }
        val size = parts.sumOf { it.entry.size }
        val buffer = ByteArrayOutputStream()
        Outgoing(parts.first().file, "同名.bin", encodedSize = size, originals = parts).archive(buffer) {}
        fun read(count: Int, limit: Long) = unpackMta(buffer.toByteArray().inputStream(), temp.newFolder(), count, limit) {}
        val result = read(3, size)
        assertEquals(3, result.size)
        parts.zip(result).forEach { (a,b) ->
            assertEquals(a.entry.name, b.entry.name)
            assertArrayEquals(a.entry.sha256, b.entry.sha256)
        }
        assertTrue(runCatching { read(2, size) }.isFailure)
        assertTrue(runCatching { read(3, size - 1) }.isFailure)
        assertTrue(runCatching { read(3, size + 1) }.isFailure)
    }
}
