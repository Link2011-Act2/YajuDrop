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
    val alias = "YajuDrop-LAN"
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    if (!store.containsAlias(alias)) {
        KeyPairGenerator.getInstance("RSA", "AndroidKeyStore").apply {
            initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setKeySize(2048)
                .setDigests("SHA-256", "SHA-384", "SHA-512")
                .setSignaturePaddings("PKCS1", "PSS")
                .setCertificateSubject(X500Principal("CN=YajuDrop"))
                .setCertificateNotAfter(Date(System.currentTimeMillis() + 3650L * 86400000L))
                .build())
            generateKeyPair()
        }
    }
    return Identity(store.getKey(alias, null) as PrivateKey, store.getCertificate(alias) as X509Certificate)
}
