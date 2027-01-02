package jp.linkserver.yajudrop.transfer.quickshare

import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import jp.linkserver.yajudrop.container.MAX_CONTENT
import jp.linkserver.yajudrop.container.MAX_FILES
import jp.linkserver.yajudrop.transfer.PeerChanged
import jp.linkserver.yajudrop.transfer.Outgoing
import jp.linkserver.yajudrop.transfer.Peer
import jp.linkserver.yajudrop.transfer.namePreview
import jp.linkserver.yajudrop.transfer.parseNames
import jp.linkserver.yajudrop.transfer.TRANSFER_IDLE_MS
import jp.linkserver.yajudrop.transfer.encodingGraceMs
import jp.linkserver.yajudrop.transfer.isTransferPngName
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
    // This is a well-formed offer of a kind we cannot receive. Keep it in order
    // with the pairing frames so the receiver can send UNSUPPORTED before closing.
    data object UnsupportedOffer : ShareFrame
    data class Introduction(val files: List<ShareFile>, val text: Boolean = false,
        val originalNames: List<String> = emptyList()) : ShareFrame {
        val size = files.sumOf { it.size }

        // Only a single generated PNG is encoded after the recipient accepts.
        fun idleLimitMs(transferred: Long): Long = TRANSFER_IDLE_MS +
            if (transferred == 0L && !text && files.singleOrNull()?.name?.isTransferPngName() == true)
                encodingGraceMs(size) else 0L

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
    // Optional protobuf extension. Older YajuDrop readers skip unknown fields.
    private const val NAMES_FIELD = 53317
    fun preview(peer: Peer, payload: Outgoing) =
        if (peer.quickTarget.isNotEmpty()) payload.namePreview(MAX_FRAME - 1024) else ""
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

    fun introduction(file: ShareFile) = introduction(listOf(file))

    fun introduction(files: List<ShareFile>, textTitle: String? = null, preview: String = ""): ByteArray {
        require(files.isNotEmpty() && (textTitle == null || files.size == 1))
        val result = frame(1, proto {
            for (file in files) {
                if (textTitle != null) writeByteArray(2, proto {
                    writeString(2, textTitle)
                    writeEnum(3, 1) // TextMetadata.TEXT
                    writeInt64(4, file.payloadId)
                    writeInt64(5, file.size)
                    writeInt64(6, random.nextLong().ushr(1))
                }) else writeByteArray(1, proto {
                    writeString(1, file.name)
                    writeEnum(2, when (file.mime.substringBefore('/')) {
                        "image" -> 1
                        "video" -> 2
                        "audio" -> 4
                        else -> 5 // DOCUMENT
                    })
                    writeInt64(3, file.payloadId)
                    writeInt64(4, file.size)
                    writeString(5, file.mime)
                    writeInt64(6, random.nextLong().ushr(1))
                })
            }
            writeBool(6, true)
            writeEnum(8, 1)
            if (preview.isNotEmpty()) writeString(NAMES_FIELD, preview)
        })
        if (result.size > MAX_FRAME) throw UnsupportedShare()
        return result
    }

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

    fun decode(bytes: ByteArray, messageName: String = "message.txt"): ShareFrame {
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
                18, 26, 34, 42, 50, 58, 66 -> {
                    require(body == null)
                    val field = tag ushr 3
                    kind = if (field < 7) field - 1 else field // CANCEL has no body
                    body = readByteArray()
                }
                else -> skip(tag)
            }
        }
        require(type != null && (kind == 0 || kind == type))
        return when (type) {
            1 -> parseIntroduction(requireNotNull(body), messageName)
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

    private fun parseIntroduction(bytes: ByteArray, messageName: String): ShareFrame {
        val files = mutableListOf<ShareFile>()
        var text = false
        var preview: String? = null
        bytes.fields { tag ->
            when (tag) {
                10 -> {
                    if (text || files.size >= MAX_FILES) return ShareFrame.UnsupportedOffer
                    files += parseFile(readByteArray())
                }
                18 -> {
                    if (files.isNotEmpty()) return ShareFrame.UnsupportedOffer
                    files += parseText(readByteArray(), messageName) ?: return ShareFrame.UnsupportedOffer
                    text = true
                }
                NAMES_FIELD * 8 + 2 -> {
                    require(preview == null)
                    preview = readStringRequireUtf8()
                }
                34, 42, 58 -> return ShareFrame.UnsupportedOffer // Wi-Fi credentials, apps, streams
                26 -> if (readStringRequireUtf8().isNotEmpty()) return ShareFrame.UnsupportedOffer
                64 -> if (readEnum() !in 0..1) return ShareFrame.UnsupportedOffer
                88, 96 -> if (readBool()) return ShareFrame.UnsupportedOffer
                else -> skip(tag)
            }
        }
        if (files.isEmpty()) return ShareFrame.UnsupportedOffer
        if (preview != null) require(!text && files.singleOrNull()?.name?.isTransferPngName() == true)
        return ShareFrame.Introduction(files, text, parseNames(preview.orEmpty()))
    }

    private fun parseText(bytes: ByteArray, messageName: String): ShareFile? {
        var type: Int? = null
        var id: Long? = null
        var size: Long? = null
        bytes.fields { tag ->
            when (tag) {
                24 -> { require(type == null); type = readEnum() }
                32 -> { require(id == null); id = readInt64() }
                40 -> { require(size == null); size = readInt64() }
                else -> skip(tag)
            }
        }
        val length = size ?: return null
        if (type !in 1..4 || length !in 1L..32768L) return null
        return ShareFile(id ?: return null, messageName, length, jp.linkserver.yajudrop.transfer.CLIP_MIME)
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
