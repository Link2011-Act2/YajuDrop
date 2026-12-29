package jp.linkserver.yajudrop.transfer.lan

import java.net.Socket
import java.security.*
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.*

internal fun ByteArray.hex() = joinToString("") { "%02X".format(it) }
internal fun X509Certificate.fingerprint() =
    MessageDigest.getInstance("SHA-256").digest(encoded).hex()

/** Only this application's key may be offered, even if other aliases exist. */
class Identity(private val key: PrivateKey, private val cert: X509Certificate) {
    val fingerprint = cert.fingerprint()
    private val keys = object : X509ExtendedKeyManager() {
        override fun getClientAliases(type: String, issuers: Array<out Principal>?) =
            if (type == key.algorithm) arrayOf("local") else null
        override fun getServerAliases(type: String, issuers: Array<out Principal>?) = getClientAliases(type, issuers)
        override fun chooseClientAlias(types: Array<out String>, issuers: Array<out Principal>?, socket: Socket?) =
            if (key.algorithm in types) "local" else null
        override fun chooseServerAlias(type: String, issuers: Array<out Principal>?, socket: Socket?) =
            if (type == key.algorithm) "local" else null
        override fun chooseEngineServerAlias(type: String, issuers: Array<out Principal>?, engine: SSLEngine?) =
            chooseServerAlias(type, issuers, null)
        override fun chooseEngineClientAlias(types: Array<out String>, issuers: Array<out Principal>?, engine: SSLEngine?) =
            chooseClientAlias(types, issuers, null)
        override fun getCertificateChain(alias: String) = arrayOf(cert)
        override fun getPrivateKey(alias: String) = key
    }

    fun context(trust: PeerTrust): SSLContext = SSLContext.getInstance("TLS").apply {
        init(arrayOf(keys), arrayOf(trust), null)
    }
}

/** Discover self-signed identities, pin the exact DER fingerprint on every data connection. */
class PeerTrust(private val pin: String? = null) : X509TrustManager {
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) = check(chain)

    private fun check(chain: Array<out X509Certificate>) {
        val leaf = chain.singleOrNull() ?: throw CertificateException("Expected a LocalSend certificate")
        if (pin != null && !leaf.fingerprint().equals(pin, ignoreCase = true)) {
            throw CertificateException("Peer changed")
        }
        try {
            leaf.checkValidity()
            leaf.verify(leaf.publicKey)
        } catch (e: GeneralSecurityException) {
            throw CertificateException(e)
        }
    }
}
