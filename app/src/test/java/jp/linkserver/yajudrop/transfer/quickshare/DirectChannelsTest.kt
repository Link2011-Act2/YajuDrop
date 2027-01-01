package jp.linkserver.yajudrop.transfer.quickshare

import jp.linkserver.yajudrop.transfer.PeerChanged
import org.junit.Assert.*
import org.junit.Test

class DirectChannelsTest {
    @Test fun onlyExplicitNearbyCapabilitiesEnableDirect() {
        assertNull(DirectCapability.parse("off"))
        assertEquals(DirectCapability.FIVE, DirectCapability.parse("five"))
        assertEquals(DirectCapability.AUTO, DirectCapability.parse("auto"))
        assertEquals(DirectCapability.CHANNELS, DirectCapability.parse("channels"))
        assertThrows(PeerChanged::class.java) { DirectCapability.parse("unknown") }
    }

    @Test fun bothPeersChooseComplementaryRolesAndTheSameChannel() {
        val lists = listOf(emptySet(), setOf(5180), setOf(5660, 5680), setOf(5680, 5500, 5660),
            setOf(5720, 5680), setOf(5680, 5660))
        for (a in lists) for (b in lists) for (host in listOf(true, false)) {
            val local = DirectChannels.plan(host, a, b)
            val remote = DirectChannels.plan(!host, b, a)
            assertEquals(local.map { it.copy(host = !it.host) }, remote)
            val common = a.intersect(b)
            if (common.isEmpty()) {
                assertEquals(listOf(DirectChannels.Plan(host, 0)), local)
            } else {
                assertEquals(2, local.size)
                assertNotEquals(local.first().host, local.last().host)
                assertTrue(local.all { it.frequency in common })
                if (a.size < b.size) assertTrue(local.first().host)
                if (common.size > 1) assertNotEquals(local.first().frequency, local.last().frequency)
            }
        }
    }

    @Test fun controlMessageIsBoundedAndRejectsInvalidHints() {
        for (values in listOf(emptySet(), (5180..5200).toSet(), (5500..5539).toSet())) {
            val wire = DirectOffer.encode(DirectChannels.encode(values))
            assertTrue(DirectOffer.matches(wire))
            assertEquals(values, DirectChannels.decode(DirectOffer.decode(wire)))
        }
        for (invalid in listOf("", "skip", "channels 2412", "channels 5180,5180",
            "channels 5180,", "channels 65536", "channels 55xx", "channels " + "5680,".repeat(40) + "5700")) {
            assertThrows(IllegalArgumentException::class.java) { DirectChannels.decode(invalid) }
        }
    }
}
