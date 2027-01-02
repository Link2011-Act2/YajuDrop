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
        val lists = listOf(emptySet(), setOf(5180), setOf(5660, 5680), setOf(5240, 5180, 5660),
            setOf(5720, 5745), setOf(5240, 5180))
        for (a in lists) for (b in lists) for (host in listOf(true, false)) {
            val local = DirectChannels.plan(host, a, b)
            val remote = DirectChannels.plan(!host, b, a)
            assertEquals(local.map { it.copy(host = !it.host) }, remote)
            val common = a.intersect(b).filter(DirectChannels::fast5GHz)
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

    @Test fun stationChannelCanBeHostedByEitherPeerWithoutWaitingForRadarChecks() {
        val reported = listOf(2412, 5180, 5240, 5260, 5500, 5720, 5745, 5955)
        val station = DirectChannels.candidates(5240, reported)
        val unassociated = DirectChannels.candidates(-1, reported)
        assertEquals(setOf(5240), station)
        assertEquals(setOf(5180, 5240, 5745), unassociated)
        assertEquals(unassociated, DirectChannels.candidates(5500, reported))
        assertEquals(unassociated, DirectChannels.candidates(5200, reported))
        assertEquals(listOf(DirectChannels.Plan(true, 5240), DirectChannels.Plan(false, 5240)),
            DirectChannels.plan(false, station, unassociated))
    }

    @Test fun onlyTheActivePermittedNonDfsChannelCanImproveAPrediction() {
        val allowed = listOf(5180, 5240, 5660)
        assertEquals(setOf(5240), DirectChannels.clientHints(5240, allowed, false))
        for (station in listOf(-1, 2412, 5200, 5660, 5955)) {
            assertTrue(DirectChannels.clientHints(station, allowed, false).isEmpty())
        }
        assertEquals(setOf(5180, 5240), DirectChannels.clientHints(-1, allowed, true))
        assertTrue(DirectChannels.clientHints(5240, emptyList(), false).isEmpty())
    }

    @Test fun unassociatedDfsOnlyClientCanFollowTheStationOnAnAllowedChannel() {
        val dfsOnly = listOf(5660, 5680, 5700, 5720)
        val station = DirectChannels.candidates(5240, listOf(5180, 5240))
        val current = DirectChannels.candidates(-1, dfsOnly)
        assertTrue(current.isEmpty())
        val allowed = DirectChannels.candidates(-1, dfsOnly + listOf(5180, 5200, 5220, 5240))
        assertEquals(listOf(DirectChannels.Plan(true, 5240), DirectChannels.Plan(false, 5240)),
            DirectChannels.plan(false, station, allowed))
        assertEquals(listOf(DirectChannels.Plan(false, 5240), DirectChannels.Plan(true, 5240)),
            DirectChannels.plan(true, allowed, station))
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
