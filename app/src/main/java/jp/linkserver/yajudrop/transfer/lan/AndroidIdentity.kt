package jp.linkserver.yajudrop.transfer.lan

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Date
import javax.security.auth.x500.X500Principal

@Synchronized
fun androidIdentity(): Identity {
    val alias = "YajuDrop-LAN-EC"
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    if (!store.containsAlias(alias)) {
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
            initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(java.security.spec.ECGenParameterSpec("secp256r1"))
                // Conscrypt passes the TLS transcript digest to the KeyStore signature provider.
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                .setCertificateSubject(X500Principal("CN=YajuDrop"))
                .setCertificateNotAfter(Date(System.currentTimeMillis() + 3650L * 86400000L))
                .build())
            generateKeyPair()
        }
    }
    return Identity(store.getKey(alias, null) as PrivateKey, store.getCertificate(alias) as X509Certificate)
}
