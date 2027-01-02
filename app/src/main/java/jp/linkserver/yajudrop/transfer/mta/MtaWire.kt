package jp.linkserver.yajudrop.transfer.mta

import jp.linkserver.yajudrop.transfer.*
import java.io.*
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import org.json.JSONObject

internal data class Message(val kind: String, val id: String, val name: String, val body: JSONObject) {
    companion object {
        fun parse(text: String): Message {
            val fields = text.substringBefore('?').split(':')
            require(fields.size == 3 && fields[1].toIntOrNull() != null)
            return Message(fields[0], fields[1], fields[2], JSONObject(text.substringAfter('?', "{}")))
        }
    }
}

internal fun acceptKey(nonce: String): String = Base64.getEncoder().encodeToString(
    MessageDigest.getInstance("SHA-1").digest((nonce + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encodeToByteArray()))

// Only serves one WebSocket and one archive on the temporary P2P interface.
internal class MtaWire(socket: Socket) {
    private val input = DataInputStream(socket.getInputStream().buffered())
    val output = DataOutputStream(socket.getOutputStream().buffered(128 * 1024))

    private fun headers(): List<String> {
        var remaining = 16384
        return buildList {
            while (true) {
                val line = buildString {
                    while (true) {
                        if (--remaining < 0) throw IOException("MTA headers too long")
                        val c = input.readUnsignedByte().toChar()
                        if (c == '\n') break
                        if (c != '\r') append(c)
                    }
                }
                if (line.isEmpty()) break
                add(line)
            }
        }
    }

    fun respond(text: String) {
        output.writeBytes(text + "\r\n\r\n")
        output.flush()
    }

    fun upgrade() {
        val request = headers()
        require(request.first().startsWith("GET /websocket "))
        val key = request.single { it.startsWith("Sec-WebSocket-Key:", true) }.substringAfter(':').trim()
        respond("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${acceptKey(key)}")
    }

    fun download(task: String) {
        val path = headers().first().split(' ')
        require(path[0] == "GET" && path[1].substringBefore('?') == "/download")
        require(path[1].substringAfter('?').split('&').contains("taskId=$task"))
        respond("HTTP/1.1 200 OK\r\nContent-Type: application/zip\r\nConnection: close")
    }

    private fun frame(op: Int, bytes: ByteArray) {
        require(bytes.size <= 65535)
        output.writeByte(128 or op)
        if (bytes.size < 126) output.writeByte(bytes.size) else {
            output.writeByte(126)
            output.writeShort(bytes.size)
        }
        output.write(bytes)
        output.flush()
    }

    fun send(text: String) = frame(1, text.encodeToByteArray())

    fun next(): Message {
        while (true) {
            val op = input.readUnsignedByte()
            val size = input.readUnsignedByte()
            require(op and 128 != 0 && size and 128 != 0)
            val length = when (val n = size and 127) {
                126 -> input.readUnsignedShort()
                127 -> throw IOException("Oversized MTA message")
                else -> n
            }
            val mask = ByteArray(4).also { input.readFully(it) }
            val bytes = ByteArray(length).also { input.readFully(it) }
            for (i in bytes.indices) bytes[i] = (bytes[i].toInt() xor mask[i % 4].toInt()).toByte()
            when (op) {
                129 -> return Message.parse(bytes.decodeToString(throwOnInvalidSequence = true))
                137 -> frame(10, bytes)
                138 -> continue
                else -> throw TransferStopped()
            }
        }
    }
}
