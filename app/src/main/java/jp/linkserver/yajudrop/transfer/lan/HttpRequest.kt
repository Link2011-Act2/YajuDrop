package jp.linkserver.yajudrop.transfer.lan

import jp.linkserver.yajudrop.container.pump

import org.json.JSONObject
import java.io.*
import java.net.URLDecoder
import java.nio.charset.StandardCharsets.US_ASCII

/** One HTTP/1.x request. Only the negotiated probe permits a second request. Never buffer a file body with the headers. */
internal class HttpRequest(socket: InputStream, private val output: OutputStream) {
    private val input = socket.buffered(65536)
    val method: String
    val path: String
    val query: Map<String, String>
    val length: Long?
    val body: InputStream

    init {
        val request = input.line(4096).split(' ')
        requireHttp(request.size == 3 && request[2] in setOf("HTTP/1.0", "HTTP/1.1"))
        method = request[0]
        val target = request[1]
        requireHttp(target.startsWith(ROOT), 404)
        path = target.substringBefore('?').removePrefix(ROOT)
        query = target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
        }
        var budget = 16384
        val headers = mutableMapOf<String, String>()
        while (true) {
            val header = input.line(budget)
            if (header.isEmpty()) break
            budget -= header.length + 2
            val key = header.substringBefore(':').lowercase()
            requireHttp(':' in header && budget >= 0 && key.isNotBlank() && key.trim() == key)
            if (key == "content-length" || key == "transfer-encoding") requireHttp(key !in headers)
            headers[key] = header.substringAfter(':').trim()
        }
        val encoding = headers["transfer-encoding"]
        length = headers["content-length"]?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: throw HttpError(400) }
        requireHttp(encoding == null || (length == null && encoding.equals("chunked", true)))
        body = Body(input, length ?: 0, encoding != null)
        if (headers["expect"].equals("100-continue", true)) {
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
            output.flush()
        }
    }

    fun json(): JSONObject {
        requireHttp(length == null || length <= MAX_JSON, 413)
        val data = ByteArrayOutputStream()
        body.pump(MAX_JSON.toLong()) { bytes, n, _ -> data.write(bytes, 0, n) }
        return jsonObject(data.toString("UTF-8"))
    }

    private class Body(val input: InputStream, var remaining: Long, val chunked: Boolean) : InputStream() {
        var first = true
        var end = false
        override fun read(): Int {
            val byte = ByteArray(1)
            return if (read(byte) < 0) -1 else byte[0].toInt() and 255
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (end) return -1
            if (remaining == 0L && chunked) {
                if (!first) requireHttp(input.line(0).isEmpty())
                first = false
                remaining = input.line(64).substringBefore(';').toLongOrNull(16) ?: throw HttpError(400)
                requireHttp(remaining >= 0)
                if (remaining == 0L) requireHttp(input.line(0).isEmpty())
            }
            if (remaining == 0L) {
                end = true
                return -1
            }
            val n = input.read(b, off, minOf(remaining, len.toLong()).toInt())
            if (n < 0) throw EOFException()
            remaining -= n
            return n
        }
    }
}

private fun InputStream.line(max: Int): String {
    val line = ByteArrayOutputStream()
    while (line.size() <= max) {
        val ch = read()
        if (ch == 13) {
            requireHttp(read() == 10)
            return line.toString("ISO-8859-1")
        }
        if (ch == -1) throw EOFException()
        requireHttp(ch >= 32 || ch == 9)
        line.write(ch)
    }
    throw HttpError(400)
}

internal fun OutputStream.reply(code: Int, json: JSONObject? = null, keepAlive: Boolean = false) {
    val data = json?.toString()?.toByteArray() ?: byteArrayOf()
    val status = if (code == 200) "OK" else "Error"
    write(("HTTP/1.1 $code $status\r\nConnection: ${if (keepAlive) "keep-alive" else "close"}\r\nContent-Type: application/json\r\n" +
        "Content-Length: ${data.size}\r\n\r\n").toByteArray(US_ASCII))
    write(data)
    flush()
}
