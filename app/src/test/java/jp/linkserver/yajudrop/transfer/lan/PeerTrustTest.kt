package jp.linkserver.yajudrop.transfer.lan

import jp.linkserver.yajudrop.transfer.Peer
import jp.linkserver.yajudrop.transfer.Route
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test
import java.security.cert.CertificateException
import java.security.cert.X509Certificate

class PeerTrustTest {
    private fun rejects(trust: PeerTrust, vararg chain: X509Certificate) {
        assertThrows(CertificateException::class.java) { trust.checkClientTrusted(chain, "EC") }
        assertThrows(CertificateException::class.java) { trust.checkServerTrusted(chain, "EC") }
    }

    @Test fun discoveryChecksValidityAndSelfSignatureEvenWithoutAPin() {
        val trust = PeerTrust()
        val issuer = HeldCertificate.Builder().certificateAuthority(0).build()
        val signed = HeldCertificate.Builder().signedBy(issuer).build().certificate
        val expired = HeldCertificate.Builder().validityInterval(0, 86_400_000).build().certificate
        rejects(trust)
        rejects(trust, expired)
        rejects(trust, signed)
        rejects(trust, signed, issuer.certificate)
        rejects(PeerTrust(expired.fingerprint()), expired)
        rejects(PeerTrust(signed.fingerprint()), signed)
    }

    @Test fun matchingNameDoesNotReplaceThePinnedIdentity() {
        val first = HeldCertificate.Builder().commonName("LocalSend").build().certificate
        val second = HeldCertificate.Builder().commonName("LocalSend").build().certificate
        val trust = PeerTrust(first.fingerprint().lowercase())
        trust.checkServerTrusted(arrayOf(first), "EC")
        trust.checkClientTrusted(arrayOf(first), "EC")
        rejects(trust, second)
    }

    @Test fun registrationBindsTheAdvertisedFingerprintToTls() {
        val actual = HeldCertificate.Builder().build().certificate.fingerprint()
        val sender = Peer(Route.LAN, "Device", "127.0.0.1", PORT, actual, yajuModel = true)
        assertEquals(sender, sender.json().put("fingerprint", actual.lowercase()).peer(sender.address, actual))
        val different = HeldCertificate.Builder().build().certificate.fingerprint()
        val error = assertThrows(HttpError::class.java) { sender.json().peer(sender.address, different) }
        assertEquals(403, error.status)
        assertThrows(HttpError::class.java) { sender.json().put("protocol", "http").peer(sender.address, actual) }
    }
}
