package jp.linkserver.yajudrop.transfer.quickshare

import org.junit.Assert.*
import org.junit.Test

class DirectOfferTest {
    @Test fun sixGHzUsesOnlyPrimaryChannelFrequencies() {
        fun offer(mhz: Int) = DirectOffer.Group("DIRECT-0123456789abcdef", DirectOffer.secret(), mhz,
            49123, "AB".repeat(32), DirectOffer.secret())
        for (mhz in listOf(5935, 5955, 5975, 6415, 7115)) {
            assertEquals(mhz, DirectOffer.parse(offer(mhz).message()).frequency)
        }
        for (mhz in listOf(5925, 5965, 7125)) {
            assertThrows(IllegalArgumentException::class.java) { offer(mhz) }
        }
    }

    @Test fun publicPairingDoesNotEnableDirect() {
        val key = ShareProtocol.key()
        assertSame(ShareFrame.Key, ShareProtocol.decode(key))
        assertFalse(DirectOffer.matches(key))
    }

    @Test fun legacyPrivateAdvertisementsKeepTheSelectedDiscoveryIdentity() {
        val legacy = byteArrayOf(0xf2.toByte(), 3, 89, 68, 1)
        val base = LinkRoles.advertise(Endpoint.encode("Phone"), false)
        val advert = base + legacy
        assertFalse(LinkRoles.supportsBulk(base))
        assertTrue(LinkRoles.supportsBulk(advert))
        assertEquals(LinkRoles.target(base), LinkRoles.target(advert))
        assertTrue(LinkRoles.accepts(LinkRoles.target(base), advert))
        assertFalse(LinkRoles.supportsBulk(advert.copyOf(advert.lastIndex)))
        assertFalse(LinkRoles.supportsBulk(LinkRoles.callback(base) + legacy))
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

    @Test fun onlyNegotiatedLinkLocalIPv6CanExtendAnOffer() {
        val address = java.net.InetAddress.getByName("fe80::1234") as java.net.Inet6Address
        val offer = DirectOffer.Group("DIRECT-0123456789abcdef", DirectOffer.secret(), 2412, 49123,
            "AB".repeat(32), DirectOffer.secret(), address)
        val encoded = DirectOffer.encode(offer.message())
        assertTrue(DirectOffer.matches(encoded))
        assertEquals(address, DirectOffer.parse(DirectOffer.decode(encoded), dualStack = true).ipv6)
        assertThrows(IllegalArgumentException::class.java) { DirectOffer.parse(offer.message()) }
        val base = offer.message().substringBeforeLast(' ')
        assertNull(DirectOffer.parse(base, dualStack = true).ipv6)
        for (invalid in listOf("::", "::1", "ff02::1", "2001:db8::1", "192.0.2.1")) {
            val bytes = java.net.InetAddress.getByName(invalid).address
            assertNull(DirectOffer.linkLocalAddress(bytes))
            val value = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            assertThrows(IllegalArgumentException::class.java) { DirectOffer.parse("$base $value", dualStack = true) }
        }
    }

    @Test fun legacyPrivateOfferIsBoundedAndHasNoDestinationAddress() {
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
