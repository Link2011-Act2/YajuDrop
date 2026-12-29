package jp.linkserver.yajudrop.transfer.quickshare

import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import jp.linkserver.yajudrop.container.MAX_CONTENT
import jp.linkserver.yajudrop.container.MAX_FILES
import jp.linkserver.yajudrop.transfer.PeerChanged
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.SecureRandom

internal data class ShareFile(val payloadId: Long, val name: String, val size: Long, val mime: String) {
    init {
        require(name.isNotBlank() && name != "." && name != ".." && name.encodeToByteArray().size <= 4096)
        require(name.none { it == '/' || it == '\\' || it.isISOControl() })
        require(mime.isNotBlank() && mime.encodeToByteArray().size <= 512 && mime.none { it.isISOControl() })
        require(size in 0..MAX_CONTENT)
    }
}

internal class UnsupportedShare : IOException()

internal sealed interface ShareFrame {
    data object Key : ShareFrame
    data object Unpaired : ShareFrame
    data class Introduction(val files: List<ShareFile>) : ShareFrame {
        val size = files.sumOf { it.size }

        init {
            require(files.size in 1..MAX_FILES && size in 0..MAX_CONTENT)
            require(files.distinctBy { it.payloadId }.size == files.size)
        }
    }
    data class Response(val status: Int) : ShareFrame
    data object Cancel : ShareFrame
    data object Other : ShareFrame
}

/**
 * File sharing subset of google/nearby sharing/proto/wire_format.proto, inside encrypted
 * Connections BYTES payloads. No recursive traversal of unknown fields or protobuf groups.
 */
internal object ShareProtocol {
    const val ACCEPT = 1
    const val REJECT = 2
    const val NO_SPACE = 3
    const val UNSUPPORTED = 4
    const val TIMEOUT = 5
    private const val MAX_FRAME = 32 * 1024
    private val random = SecureRandom()

    // A public peer has no shared contact certificate. Use the protocol's random placeholders,
    // report UNABLE (never SUCCESS) and require an explicit PIN decision on every connection.
    fun key(): ByteArray = frame(3, proto {
        writeByteArray(1, ByteArray(72).also(random::nextBytes))
        writeByteArray(2, ByteArray(6).also(random::nextBytes))
    })

    fun unpaired(): ByteArray = frame(4, proto {
        writeEnum(1, 3)
        writeEnum(2, 1) // Android
    })

    fun introduction(file: ShareFile): ByteArray = frame(1, proto {
        writeByteArray(1, proto {
            writeString(1, file.name)
            writeEnum(2, 1) // IMAGE
            writeInt64(3, file.payloadId)
            writeInt64(4, file.size)
            writeString(5, file.mime)
            writeInt64(6, random.nextLong().ushr(1))
        })
        // Ask the receiver to negotiate a faster link on acceptance. The FILE itself
        // remains gated on both PIN decisions in ShareSession.
        writeBool(6, true) // start_transfer
        writeEnum(8, 1) // NEARBY_SHARE
    })

    fun response(status: Int): ByteArray = frame(2, proto { writeEnum(1, status) })
    fun cancel(): ByteArray = frame(6)

    // Android can announce the sender's decision before the introduction. This is not
    // permission to receive a FILE. Still require a valid introduction and local consent.
    suspend fun readIntroduction(read: suspend () -> ShareFrame): ShareFrame.Introduction {
        val first = read()
        val offer = if (first == ShareFrame.Response(ACCEPT)) read() else first
        return offer as? ShareFrame.Introduction ?: throw UnsupportedShare()
    }

    // Android Quick Share sends a start_transfer update after acceptance as well.
    // For this frame the field number is 7, not type + 1 (CANCEL has no body).
    fun startTransfer(): ByteArray = frame(7, proto {
        writeFloat(1, 0f)
        writeBool(2, true)
    }, field = 7)

    private fun frame(type: Int, body: ByteArray? = null, field: Int = type + 1): ByteArray = proto {
        writeEnum(1, 1)
        writeByteArray(2, proto {
            writeEnum(1, type)
            if (body != null) writeByteArray(field, body)
        })
    }

    private inline fun proto(block: CodedOutputStream.() -> Unit): ByteArray {
        val out = ByteArrayOutputStream()
        CodedOutputStream.newInstance(out, 256).apply(block).flush()
        return out.toByteArray()
    }

    fun decode(bytes: ByteArray): ShareFrame {
        require(bytes.size in 1..MAX_FRAME)
        var version: Int? = null
        var v1: ByteArray? = null
        bytes.fields { tag ->
            when (tag) {
                8 -> { require(version == null); version = readEnum() }
                18 -> { require(v1 == null); v1 = readByteArray() }
                else -> skip(tag)
            }
        }
        require(version == 1)
        var type: Int? = null
        var body: ByteArray? = null
        var kind = 0
        requireNotNull(v1).fields { tag ->
            when (tag) {
                8 -> { require(type == null); type = readEnum() }
                18, 26, 34, 42, 50 -> {
                    require(body == null)
                    kind = (tag ushr 3) - 1
                    body = readByteArray()
                }
                else -> skip(tag)
            }
        }
        require(type != null && (kind == 0 || kind == type))
        return when (type) {
            1 -> parseIntroduction(requireNotNull(body))
            2 -> ShareFrame.Response(status(requireNotNull(body)))
            3 -> parseKey(requireNotNull(body))
            4 -> {
                when (status(requireNotNull(body))) {
                    1, 3 -> ShareFrame.Unpaired
                    else -> throw PeerChanged()
                }
            }
            6 -> ShareFrame.Cancel
            else -> ShareFrame.Other
        }
    }

    private fun parseKey(bytes: ByteArray): ShareFrame {
        var signature = false
        var hash = false
        bytes.fields { tag ->
            when (tag) {
                10 -> { require(!signature && readByteArray().size in 1..256); signature = true }
                18 -> { require(!hash && readByteArray().size == 6); hash = true }
                else -> skip(tag)
            }
        }
        require(signature && hash)
        return ShareFrame.Key
    }

    private fun status(bytes: ByteArray): Int {
        var status: Int? = null
        bytes.fields { tag ->
            if (tag == 8) {
                require(status == null)
                status = readEnum()
            } else skip(tag)
        }
        return requireNotNull(status)
    }

    private fun parseIntroduction(bytes: ByteArray): ShareFrame.Introduction {
        val files = mutableListOf<ShareFile>()
        bytes.fields { tag ->
            when (tag) {
                10 -> {
                    if (files.size >= MAX_FILES) throw UnsupportedShare()
                    files += parseFile(readByteArray())
                }
                18, 34, 42, 58 -> throw UnsupportedShare() // text, Wi-Fi credentials, apps, streams
                26 -> if (readStringRequireUtf8().isNotEmpty()) throw UnsupportedShare()
                64 -> if (readEnum() !in 0..1) throw UnsupportedShare()
                88, 96 -> if (readBool()) throw UnsupportedShare()
                else -> skip(tag)
            }
        }
        if (files.isEmpty()) throw UnsupportedShare()
        return ShareFrame.Introduction(files)
    }

    private fun parseFile(bytes: ByteArray): ShareFile {
        var name: String? = null
        var mime: String? = null
        var id: Long? = null
        var size: Long? = null
        bytes.fields { tag ->
            when (tag) {
                10 -> { require(name == null); name = readStringRequireUtf8() }
                24 -> { require(id == null); id = readInt64() }
                32 -> { require(size == null); size = readInt64() }
                42 -> { require(mime == null); mime = readStringRequireUtf8() }
                // The remote parent directory never becomes a local path.
                else -> skip(tag)
            }
        }
        return ShareFile(requireNotNull(id), requireNotNull(name), requireNotNull(size),
            mime?.takeIf(String::isNotBlank) ?: "application/octet-stream")
    }

    private inline fun ByteArray.fields(read: CodedInputStream.(Int) -> Unit) {
        val input = CodedInputStream.newInstance(this)
        while (!input.isAtEnd) input.read(input.readTag())
    }

    private fun CodedInputStream.skip(tag: Int) {
        require((tag and 7) !in 3..4 && skipField(tag))
    }
}
