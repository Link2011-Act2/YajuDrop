package jp.linkserver.yajudrop.transfer.quickshare.independent

import com.google.protobuf.CodedOutputStream
import jp.linkserver.yajudrop.transfer.quickshare.Endpoint
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal val random = SecureRandom()
internal fun randomBytes(count: Int) = ByteArray(count).also(random::nextBytes)
internal fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
private fun commitment(bytes: ByteArray) = MessageDigest.getInstance("SHA-512").digest(bytes)
private fun hmac(key: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").run {
    init(SecretKeySpec(key, algorithm))
    doFinal(data)
}

// RFC 5869, one SHA-256 block for each independent protocol purpose.
private fun derive(key: ByteArray, salt: ByteArray, info: ByteArray) =
    hmac(hmac(salt, key), info + 1.toByte())

private const val PROTOCOL = "AES_256_CBC-HMAC_SHA256"
private const val P256_SHA512 = 100

/** google/ukey2 v1. Commit to the exact serialized ClientFinish before seeing ServerInit. */
internal fun handshake(wire: Wire, client: Boolean): SecureChannel {
    val keys = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
    val public = keys.public as ECPublicKey
    val encoded = proto {
        writeEnum(1, 1)
        writeByteArray(2, proto {
            writeByteArray(1, public.w.affineX.toByteArray())
            writeByteArray(2, public.w.affineY.toByteArray())
        })
    }
    fun unwrap(bytes: ByteArray, type: Int) = Fields(bytes).apply {
        require(int(1) == type)
    }.message(2).apply {
        if (type != 4) require(int(1) == 1 && bytes(2).size == 32)
    }
    fun wrap(type: Int, body: ByteArray) = proto {
        writeEnum(1, type)
        writeByteArray(2, body)
    }
    val first: ByteArray
    val second: ByteArray
    val remote: Fields
    if (client) {
        val last = wrap(4, proto { writeByteArray(1, encoded) })
        first = wrap(2, proto {
            writeInt32(1, 1)
            writeByteArray(2, randomBytes(32))
            writeByteArray(3, proto {
                writeEnum(1, P256_SHA512)
                writeByteArray(2, commitment(last))
            })
            writeString(4, PROTOCOL)
        })
        wire.write(first)
        second = wire.read(8192)
        val server = unwrap(second, 3)
        require(server.int(3) == P256_SHA512)
        remote = server.message(4)
        wire.write(last)
    } else {
        first = wire.read(8192)
        val init = unwrap(first, 2)
        require(init.string(4) == PROTOCOL)
        val expected = init.messages(3).single { it.int(1) == P256_SHA512 }.bytes(2)
        require(expected.size == 64)
        second = wrap(3, proto {
            writeInt32(1, 1)
            writeByteArray(2, randomBytes(32))
            writeEnum(3, P256_SHA512)
            writeByteArray(4, encoded)
        })
        wire.write(second)
        val last = wire.read(8192)
        require(MessageDigest.isEqual(expected, commitment(last)))
        remote = unwrap(last, 4).message(1)
    }

    require(remote.int(1) == 1)
    val point = remote.message(2)
    val curve = public.params.curve
    val prime = (curve.field as ECFieldFp).p
    fun coordinate(field: Int): BigInteger {
        val data = point.bytes(field)
        require(data.size in 1..33)
        return BigInteger(data).also { require(it.signum() >= 0 && it < prime) }
    }
    val x = coordinate(1)
    val y = coordinate(2)
    require((y * y).mod(prime) == (x * x * x + curve.a * x + curve.b).mod(prime))
    val peer = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), public.params))
    val secret = KeyAgreement.getInstance("ECDH").run {
        init(keys.private)
        doPhase(peer, true)
        sha256(generateSecret())
    }
    val transcript = first + second
    fun key(purpose: String) = derive(secret, "UKEY2 v1 $purpose".toByteArray(), transcript)
    return SecureChannel(Endpoint.pin(key("auth")), key("next"), client)
}

/** D2D v1 sequence numbers span transport upgrades. Only the caller serializes writes. */
internal class SecureChannel(val pin: String, master: ByteArray, client: Boolean) {
    private class Direction(master: ByteArray, role: String) {
        private val traffic = derive(master, sha256("D2D".toByteArray()), role.toByteArray())
        private val salt = sha256("SecureMessage".toByteArray())
        val encryption = SecretKeySpec(derive(traffic, salt, "ENC:2".toByteArray()), "AES")
        private val signing = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(derive(traffic, salt, "SIG:1".toByteArray()), algorithm))
        }
        private val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        fun sign(data: ByteArray, start: Int = 0, length: Int = data.size): ByteArray {
            signing.update(data, start, length)
            return signing.doFinal()
        }
        var sequence = 0
        fun encrypt(iv: ByteArray, plain: ByteArray, buffer: ByteArray, offset: Int): Int {
            cipher.init(Cipher.ENCRYPT_MODE, encryption, IvParameterSpec(iv))
            return cipher.doFinal(plain, 0, plain.size, buffer, offset)
        }

        private var decrypted = ByteArray(0)
        fun decrypt(iv: ByteArray, bytes: ByteArray, start: Int, length: Int): Fields {
            cipher.init(Cipher.DECRYPT_MODE, encryption, IvParameterSpec(iv))
            val size = cipher.getOutputSize(length)
            if (decrypted.size < size) decrypted = ByteArray(size)
            val written = cipher.doFinal(bytes, start, length, decrypted, 0)
            return Fields(decrypted, written)
        }
    }

    private val tx = Direction(master, if (client) "client" else "server")
    private val rx = Direction(master, if (client) "server" else "client")

    private var plainBuffer: ByteArray? = null
    private var output = ByteArray(0)
    private val iv = ByteArray(16)

    fun seal(message: ByteArray) = seal(message) { bytes, length -> bytes.copyOfRange(4, length + 4) }

    // The writer holds the connection's output lock throughout consume. Reserve
    // the length prefix and encrypt straight into the final SecureMessage body.
    fun <T> seal(message: ByteArray, consume: (ByteArray, Int) -> T): T {
        random.nextBytes(iv)
        val plain = bytesField(1, message, suffix = proto { writeInt32(2, ++tx.sequence) }, reuse = plainBuffer)
        if (message.size >= 8192) plainBuffer = plain
        val header = proto {
            writeByteArray(1, proto {
                writeEnum(1, 1)
                writeEnum(2, 2)
                writeByteArray(5, iv)
                writeByteArray(6, proto { writeEnum(1, 13); writeInt32(2, 1) })
            })
        }
        // CBC with PKCS padding always adds the next block boundary, even for
        // an aligned input. The signature covers exactly HeaderAndBody.
        fun nestedSize(field: Int, length: Int) = CodedOutputStream.computeTagSize(field) +
            CodedOutputStream.computeUInt32SizeNoTag(length) + length
        val cipherSize = (plain.size / 16 + 1) * 16
        val signedSize = header.size + nestedSize(2, cipherSize)
        val size = nestedSize(1, signedSize) +
            nestedSize(2, 32)
        if (output.size < size + 4) output = ByteArray(size + 4)
        val prefix = CodedOutputStream.newInstance(output, 4, size)
        prefix.writeTag(1, 2)
        prefix.writeUInt32NoTag(signedSize)
        val signedStart = 4 + prefix.totalBytesWritten
        prefix.writeRawBytes(header)
        prefix.writeTag(2, 2)
        prefix.writeUInt32NoTag(cipherSize)
        val cipherStart = 4 + prefix.totalBytesWritten
        check(tx.encrypt(iv, plain, output, cipherStart) == cipherSize)
        val end = signedStart + signedSize
        CodedOutputStream.newInstance(output, end, size + 4 - end).apply {
            writeByteArray(2, tx.sign(output, signedStart, signedSize))
            checkNoSpaceLeft()
        }
        return consume(output, size)
    }

    fun open(bytes: ByteArray, reuse: ByteArray? = null): ByteArray {
        val packet = Fields(bytes)
        require(MessageDigest.isEqual(packet.withBytes(1, rx::sign), packet.bytes(2)))
        val content = packet.message(1)
        val header = content.message(1)
        require(header.int(1) == 1 && header.int(2) == 2 && header.int(7, 0) == 0)
        val metadata = header.message(6)
        require(metadata.int(1) == 13 && metadata.int(2) == 1)
        val iv = header.bytes(5)
        require(iv.size == 16)
        val plain = content.withBytes(2) { data, start, length ->
            rx.decrypt(iv, data, start, length)
        }
        require(plain.int(2) == rx.sequence + 1)
        rx.sequence++
        // Only hand out owned storage. The decoder reuses its scratch buffer
        // on the next frame while the previous chunk may still be queued.
        return plain.withBytes(1) { data, start, size ->
            val result = reuse?.takeIf { it.size == size } ?: ByteArray(size)
            data.copyInto(result, 0, start, start + size)
        }
    }
}
