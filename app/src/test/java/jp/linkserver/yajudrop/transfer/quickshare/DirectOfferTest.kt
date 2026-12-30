package jp.linkserver.yajudrop.transfer.quickshare

import org.junit.Assert.*
import org.junit.Test

class DirectOfferTest {
    @Test fun onlyAnExplicitCapabilityEnablesTheExtension() {
        assertSame(ShareFrame.Key, ShareProtocol.decode(ShareProtocol.key()))
        for (wifi in listOf(true, false)) {
            assertEquals(ShareFrame.DirectKey(wifi), ShareProtocol.decode(ShareProtocol.key(wifi)))
            assertFalse(DirectOffer.matches(ShareProtocol.key(wifi)))
        }
    }

    @Test fun privateCapabilitiesKeepTheSelectedDiscoveryIdentity() {
        val base = LinkRoles.advertise(Endpoint.encode("Phone"), false)
        val advert = LinkRoles.bulkAdvertisement(base)
        assertFalse(LinkRoles.supportsBulk(base))
        assertTrue(LinkRoles.supportsBulk(advert))
        assertEquals(LinkRoles.target(base), LinkRoles.target(advert))
        assertTrue(LinkRoles.accepts(LinkRoles.target(base), advert))
        assertFalse(LinkRoles.supportsBulk(advert.copyOf(advert.lastIndex)))
        assertFalse(LinkRoles.supportsBulk(LinkRoles.bulkAdvertisement(LinkRoles.callback(base))))
    }

    @Test fun widenOnlySlowFiveGhzJoins() {
        assertFalse(DirectOffer.scanAll(5240, 250))
        assertTrue(DirectOffer.scanAll(5240, 1340))
        assertFalse(DirectOffer.scanAll(2412, 1340))
        assertFalse(DirectOffer.scanAll(0, 2000))
    }

    @Test fun oneHostIsSelectedInEitherDirection() {
        for (local in listOf(true, false)) for (remote in listOf(true, false)) {
            val senderHosts = DirectOffer.host(true, local, remote)
            assertNotEquals(senderHosts, DirectOffer.host(false, remote, local))
            if (local != remote) assertEquals(local, senderHosts)
        }
    }

    @Test fun privateOfferIsBoundedAndHasNoDestinationAddress() {
        val offer = DirectOffer.Group("DIRECT-0123456789abcdef", DirectOffer.secret(), 5240, 49123,
            "AB".repeat(32), DirectOffer.secret())
        val packet = DirectOffer.encode(offer.message())
        assertTrue(DirectOffer.matches(packet))
        assertEquals(offer.message(), DirectOffer.parse(DirectOffer.decode(packet)).message())
        assertFalse(DirectOffer.matches(packet + ByteArray(300)))
        assertNotEquals(offer.ticket, offer.password)
        for (bad in listOf(offer.message() + " 192.0.2.1", offer.message().dropLast(1),
            offer.message().replace(" 5240 ", " 3100 "), offer.message().replace(" 49123 ", " 0 "),
            offer.message().replace(offer.fingerprint, "none"), "skip", "")) {
            assertThrows(IllegalArgumentException::class.java) { DirectOffer.parse(bad) }
        }
    }
}
