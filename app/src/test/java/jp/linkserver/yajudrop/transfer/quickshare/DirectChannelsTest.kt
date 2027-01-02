package jp.linkserver.yajudrop.transfer.quickshare

import jp.linkserver.yajudrop.transfer.PeerChanged
import org.junit.Assert.*
import org.junit.Test

class DirectChannelsTest {
    @Test fun ownerChoiceIsIndependentOfSenderAndReversesOnFailure() {
        val a = setOf(5500, 5660, 5680)
        val b = setOf(5660, 5680)
        for (send in listOf(true, false)) {
            fun plan(local: Int, remote: Int, bulk: Boolean = true): List<DirectChannels.Plan> {
                val size = if (bulk) 64L shl 20 else 1024L
                val primary = DirectOwner.choose(local, remote, size, a.size, b.size, true)
                val other = DirectOwner.choose(remote, local, size, b.size, a.size, false)
                val result = DirectChannels.plan(send, a, b, primary)
                assertEquals(result.map { it.copy(host = !it.host) }, DirectChannels.plan(!send, b, a, other))
                return result
            }
            assertFalse(plan(0, 0).first().host)
            assertTrue(plan(0, 78000).first().host)
            assertFalse(plan(0, 78000, false).first().host)
            assertFalse(plan(27000, 78000).first().host)
            assertEquals(listOf(true, false), plan(78000, 27000).map { it.host })
        }
        assertNull(DirectOwner.choose(-1, 30000, 10000000, 2, 3, false))
        assertNull(DirectOwner.choose(30000, -1, 10000000, 2, 3, true))
        for (tie in listOf(true, false)) assertEquals(tie, DirectOwner.choose(0, 0, 10000000, 3, 3, tie))
    }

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
            val common = a.intersect(b)
            if (common.isEmpty()) {
                assertEquals(listOf(DirectChannels.Plan(host, 0)), local)
            } else {
                assertEquals(2, local.size)
                assertNotEquals(local.first().host, local.last().host)
                assertTrue(local.all { it.frequency in common })
                if (a.size < b.size) assertTrue(local.first().host)
                if (common.size > 1 && common.all(DirectChannels::fast5GHz))
                    assertNotEquals(local.first().frequency, local.last().frequency)
            }
        }
    }

    @Test fun disconnectedPeersTryBothOwnersOnNonDfsBeforeDfs() {
        val allowed = listOf(5180, 5200, 5220, 5240, 5500, 5660, 5680)
        val a = DirectChannels.clientHints(-1, allowed, true, listOf(5500, 5660, 5680))
        val b = DirectChannels.clientHints(-1, allowed, true, listOf(5660, 5680))
        for (preferred in listOf(true, false)) {
            val plan = DirectChannels.plan(true, a, b, preferred)
            assertEquals(listOf(5180, 5180, 5240, 5660, 5680), plan.map { it.frequency })
            assertEquals(listOf(preferred, !preferred, preferred, preferred, !preferred), plan.map { it.host })
            assertEquals(listOf(5180, 5180, 5660), DirectChannels.plan(true, a, setOf(5180, 5660), preferred)
                .map { it.frequency })
            assertEquals(plan.map { it.copy(host = !it.host) }, DirectChannels.plan(false, b, a, !preferred))
        }
        // Without reciprocal idle-state information keep the existing station plan.
        assertEquals(listOf(DirectChannels.Plan(false, 5660), DirectChannels.Plan(true, 5680)),
            DirectChannels.plan(true, a, b))
        assertEquals(listOf(5180, 5200), DirectChannels.plan(true, a, setOf(5180, 5200)).map { it.frequency })
        assertEquals(setOf(5240, 5500, 5660), DirectChannels.clientHints(5240, allowed, true, listOf(5660)))
        assertEquals(setOf(5180, 5200, 5220, 5240), DirectChannels.clientHints(-1, allowed, true))
        assertTrue(DirectChannels.clientHints(-1, allowed, false, listOf(5660)).isEmpty())
    }

    @Test fun mixedPairCanReverseRolesOnSharedDfsAfterStationChannelIsRejected() {
        val allowed = listOf(5180, 5200, 5220, 5240, 5500, 5660, 5680)
        val station = DirectChannels.clientHints(5240, allowed, true, listOf(5660, 5680))
        val mobile = DirectChannels.clientHints(-1, allowed, true, listOf(5500, 5660, 5680))
        fun wire(hints: Set<Int>) = DirectChannels.decode(DirectChannels.encode(hints))
        for (sender in listOf(true, false)) {
            assertEquals(listOf(DirectChannels.Plan(sender, 5240), DirectChannels.Plan(!sender, 5240)),
                DirectChannels.plan(sender, station, wire(station)))
            assertEquals(listOf(DirectChannels.Plan(true, 5240), DirectChannels.Plan(false, 5500),
                DirectChannels.Plan(false, 5660)),
                DirectChannels.plan(sender, station, wire(mobile)))
            assertEquals(listOf(DirectChannels.Plan(false, 5240), DirectChannels.Plan(true, 5500),
                DirectChannels.Plan(true, 5660)),
                DirectChannels.plan(!sender, mobile, wire(station)))
        }
    }

    @Test fun stationProbeIsBoundedAndRequiresAPeerHint() {
        val allowed = listOf(5180, 5240, 5520, 5500, 5660)
        val station = DirectChannels.clientHints(5240, allowed, true, listOf(5660))
        assertEquals(setOf(5240, 5500, 5660), station)
        assertEquals(setOf(5240, 5500), DirectChannels.clientHints(5240, allowed, true))
        assertEquals(setOf(5240, 5660), DirectChannels.clientHints(5240, listOf(5240, 5660), true, listOf(5660)))
        val mobile = DirectChannels.clientHints(-1, allowed, true, listOf(5660))
        assertEquals(listOf(5240, 5660), DirectChannels.plan(false, station, mobile).map { it.frequency })
    }

    @Test fun visibleStationChannelDoesNotSuppressDirectFallback() {
        val allowed = listOf(5180, 5200, 5220, 5240, 5500, 5660)
        val mobile = DirectChannels.clientHints(-1, allowed, true, listOf(5500, 5660))
        for (usable in listOf(listOf(5240), listOf(5240, 5660), allowed)) {
            val station = DirectChannels.clientHints(5240, allowed, true, usable)
            val plan = DirectChannels.plan(true, station, mobile)
            assertEquals(listOf(DirectChannels.Plan(true, 5240), DirectChannels.Plan(false, 5500)), plan.take(2))
            assertEquals(plan.map { it.copy(host = !it.host) }, DirectChannels.plan(false, mobile, station))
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
