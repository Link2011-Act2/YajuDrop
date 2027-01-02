package jp.linkserver.yajudrop.transfer.lan

import jp.linkserver.yajudrop.container.*
import jp.linkserver.yajudrop.transfer.*
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.util.UUID

const val PORT = 53317
const val GROUP = "224.0.0.167"
internal const val ROOT = "/api/localsend/v2/"
internal const val MAX_JSON = 512 * 1024

internal class HttpError(val status: Int) : IOException()
internal fun requireHttp(value: Boolean, status: Int = 400) {
    if (!value) throw HttpError(status)
}

// Android's JSONTokener descends recursively. Bound nesting before parsing untrusted metadata.
internal fun jsonObject(text: String): JSONObject {
    var depth = 0
    var escaped = false
    var quoted = false
    for (c in text) {
        if (escaped) { escaped = false; continue }
        if (c == '"') { quoted = !quoted; continue }
        if (quoted) {
            if (c == '\\') escaped = true
            continue
        }
        when (c) {
            '{', '[' -> requireHttp(++depth <= 16)
            '}', ']' -> requireHttp(--depth >= 0)
            '\'', '/', '#' -> throw HttpError(400)
        }
    }
    requireHttp(depth == 0 && !quoted)
    return JSONObject(text)
}

fun localAddress(address: String): InetAddress {
    require(address.matches(Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")))
    val bytes = address.split('.').map {
        val value = it.toInt()
        require(value in 0..255 && it == value.toString())
        value.toByte()
    }.toByteArray()
    return InetAddress.getByAddress(bytes).also { require(it.isLocal()) }
}

internal fun InetAddress.isLocal() = this is Inet4Address &&
    (isSiteLocalAddress || isLinkLocalAddress || isLoopbackAddress)

internal fun Peer.json() = JSONObject().put("alias", alias).put("version", "2.2")
    .put("deviceModel", "YajuDrop").put("deviceType", "mobile").put("fingerprint", fingerprint)
    .put("port", port).put("protocol", "https").put("download", false)
    .apply {
        if (discoveryId.isNotEmpty()) put("yajuSession", discoveryId)
        if (canCompare) put("yajuProbe", 1)
        if (canPreviewNames) put("yajuNames", 1)
    }

internal fun JSONObject.peer(host: String, actual: String? = null, fallbackPort: Int = PORT): Peer {
    requireHttp(optString("protocol", "https") == "https")
    val fp = optString("fingerprint").uppercase()
    requireHttp(fp.matches(Regex("[0-9A-F]{64}")))
    requireHttp(actual == null || actual.equals(fp, true), 403)
    val port = optInt("port", fallbackPort)
    requireHttp(port in 1..65535)
    val yaju = optString("deviceModel") == "YajuDrop"
    val session = optString("yajuSession").takeIf { yaju && it.matches(Regex("[A-Za-z0-9_-]{22}")) }
    return Peer(Route.LAN, getString("alias").displayName(), host, port, fp,
        yajuModel = yaju, discoveryId = session.orEmpty(),
        canCompare = session != null && optInt("yajuProbe") == 1,
        canPreviewNames = yaju && optInt("yajuNames") == 1)
}

internal const val MAX_PREVIEW = 16 * 1024

internal data class RemoteFile(
    val id: String, val name: String, val mime: String, val length: Long, val sha256: String?,
    val token: String = UUID.randomUUID().toString(),
    val preview: String? = null,
)

internal fun JSONObject.remoteFiles(): List<RemoteFile> {
    requireHttp(length() in 1..MAX_FILES)
    return keys().asSequence().map { id ->
        val item = getJSONObject(id)
        requireHttp(id.length in 1..256 && id == item.getString("id"))
        val size = item.getLong("size")
        val name = item.getString("fileName")
        val mime = item.optString("fileType", "application/octet-stream")
        val hash = if (item.isNull("sha256")) null else item.getString("sha256")
        requireHttp(hash == null || hash.matches(Regex("[a-fA-F0-9]{64}")))
        requireHttp(size in 0..MAX_CONTENT && name.isNotBlank() && name.toByteArray().size <= 4096 &&
            name !in listOf(".", "..") && name.none { it == '/' || it == '\\' || it.isISOControl() } &&
            mime.isNotBlank() && mime.toByteArray().size <= 512 && mime.none(Char::isISOControl))
        val preview = (item.opt("preview") as? String)?.takeIf {
            length() == 1 && mime == "text/plain" && size in 1L..MAX_PREVIEW.toLong() &&
                it.encodeToByteArray().size.toLong() == size
        }
        RemoteFile(id, name, mime, size, hash, preview = preview)
    }.toList().also { requireHttp(it.sumOf(RemoteFile::length) <= MAX_CONTENT) }
}
