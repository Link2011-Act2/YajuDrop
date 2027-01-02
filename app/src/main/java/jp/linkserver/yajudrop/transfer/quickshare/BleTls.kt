package jp.linkserver.yajudrop.transfer.quickshare

import jp.linkserver.yajudrop.transfer.PeerChanged
import jp.linkserver.yajudrop.transfer.lan.Identity
import jp.linkserver.yajudrop.transfer.lan.PeerTrust
import jp.linkserver.yajudrop.transfer.lan.fingerprint
import java.io.*
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status
import javax.net.ssl.SSLException

/** TLS 1.3 records over a connected L2CAP byte stream. One reader and one writer. */
internal class BleTls(
    identity: Identity, private val client: Boolean,
    private val source: InputStream, private val sink: OutputStream,
    sixGHzSupported: Boolean = false,
) {
    private val engine = identity.context(PeerTrust()).createSSLEngine().apply {
        useClientMode = client
        enabledProtocols = arrayOf("TLSv1.3")
        if (!client) needClientAuth = true
        // With a legacy peer TLS negotiates no ALPN and the wire format stays unchanged.
        sslParameters = sslParameters.apply {
            val base = arrayOf(OWNER_RATES, DUAL_STACK, NAMES_PROTOCOL)
            applicationProtocols = if (sixGHzSupported) arrayOf(SIX_GHZ, *base) else base
        }
    }
    private companion object {
        const val NAMES_PROTOCOL = "yajudrop-names/1"
        const val DUAL_STACK = "yajudrop-names/2"
        const val OWNER_RATES = "yajudrop-names/3"
        const val SIX_GHZ = "yajudrop-names/4"
    }
    val sixGHz get() = engine.applicationProtocol == SIX_GHZ
    val ownerRates get() = sixGHz || engine.applicationProtocol == OWNER_RATES
    val dualStack get() = ownerRates || engine.applicationProtocol == DUAL_STACK
    lateinit var peerFingerprint: String
        private set
    var ownerTieBreak = false
        private set
    val previewNames get() = dualStack || engine.applicationProtocol == NAMES_PROTOCOL
    private val incoming = ByteBuffer.allocate(32768).apply { limit(0) }
    private val outgoing = ByteBuffer.allocate(32768)
    private val plain = ByteBuffer.allocate(32768).apply { limit(0) }

    private fun wrap(data: ByteBuffer) {
        outgoing.clear()
        val result = engine.wrap(data, outgoing)
        // Conscrypt can finish a server handshake without emitting a final record.
        if (result.status == Status.OK && result.handshakeStatus == HandshakeStatus.FINISHED &&
            result.bytesProduced() == 0) return
        if (result.status != Status.OK || result.bytesProduced() == 0) throw SSLException("TLS write")
        sink.write(outgoing.array(), 0, outgoing.position())
        sink.flush()
    }

    private fun unwrap() {
        plain.clear()
        while (true) {
            val result = engine.unwrap(incoming, plain)
            when (result.status) {
                Status.OK -> {
                    plain.flip()
                    return
                }
                Status.BUFFER_UNDERFLOW -> {
                    incoming.compact()
                    if (!incoming.hasRemaining()) throw SSLException("TLS record length")
                    val n = source.read(incoming.array(), incoming.position(), incoming.remaining())
                    if (n <= 0) throw EOFException()
                    incoming.position(incoming.position() + n)
                    incoming.flip()
                }
                else -> throw SSLException("TLS read")
            }
        }
    }

    private fun handshake() {
        engine.beginHandshake()
        while (true) {
            when (engine.handshakeStatus) {
                HandshakeStatus.NEED_TASK -> engine.delegatedTask.run()
                HandshakeStatus.NEED_WRAP -> wrap(ByteBuffer.allocate(0))
                HandshakeStatus.NEED_UNWRAP -> {
                    if (plain.hasRemaining()) throw SSLException("Early data")
                    unwrap()
                }
                HandshakeStatus.FINISHED, HandshakeStatus.NOT_HANDSHAKING -> return
                else -> throw SSLException("Unexpected TLS state")
            }
        }
    }

    // After the peer has said yes, its next record cannot arrive until our
    // decision. Keep reading to observe EOF without consuming that record.
    // Recheck under the same lock as the normal reader to avoid a second read.
    @Synchronized fun awaitInput(needed: () -> Boolean) {
        if (needed()) while (!plain.hasRemaining()) unwrap()
    }

    val input = DataInputStream(object : InputStream() {
        override fun read(): Int {
            awaitInput { true }
            return plain.get().toInt() and 255
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            awaitInput { true }
            val n = minOf(len, plain.remaining())
            plain.get(b, off, n)
            return n
        }
    })

    fun send(bytes: ByteArray, count: Int = bytes.size) {
        val data = ByteBuffer.wrap(bytes, 0, count)
        while (data.hasRemaining()) wrap(data)
    }

    // Both parties prove possession of their certificate in TLS. Commit to the
    // client's random contribution before learning the server's contribution.
    // No file contents or network credentials are released until both users compare the SAS.
    fun authenticate(): String {
        handshake()
        val session = engine.session
        val own = (session.localCertificates.single() as X509Certificate).fingerprint()
        val remote = (session.peerCertificates.single() as X509Certificate).fingerprint()
        if (own == remote) throw PeerChanged()
        peerFingerprint = remote
        ownerTieBreak = own < remote
        val ids = if (client) own + remote else remote + own
        val hash = MessageDigest.getInstance("SHA-256")
        val nonce = ByteArray(32).also(SecureRandom()::nextBytes)
        fun read() = ByteArray(32).also { input.readFully(it) }
        val first: ByteArray
        val second: ByteArray
        if (client) {
            first = nonce
            send(hash.digest(ids.encodeToByteArray() + first))
            second = read()
            send(first)
        } else {
            val commitment = read()
            second = nonce
            send(second)
            first = read()
            if (!MessageDigest.isEqual(commitment, hash.digest(ids.encodeToByteArray() + first))) throw PeerChanged()
        }
        return Endpoint.pin(hash.digest(("YajuDrop-BLE-1" + ids).encodeToByteArray() + first + second))
    }
}
