package jp.linkserver.yajudrop.transfer.nearby

import org.json.JSONObject
import java.util.UUID
import jp.linkserver.yajudrop.container.MAX_CONTENT
import jp.linkserver.yajudrop.container.InvalidContainer

internal data class Envelope(val transfer: String, val payload: Long, val size: Long, val preset: String) {
    init {
        require(UUID.fromString(transfer).toString() == transfer && size in 1..MAX_CONTENT)
        require(preset.matches(Regex("[a-zA-Z0-9_.-]{1,64}")))
    }
    fun bytes(): ByteArray = JSONObject().put("v", 1).put("id", transfer)
        .put("payload", payload.toString()).put("size", size).put("preset", preset).toString().toByteArray()

    companion object {
        fun parse(bytes: ByteArray): Envelope {
            require(bytes.size in 1..512)
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            require(json.getInt("v") == 1)
            return Envelope(json.getString("id"), json.getString("payload").toLong(),
                json.getLong("size"), json.getString("preset"))
        }
    }
}

/** A connection carries exactly one transfer. FILE start, completion and BYTES can race. */
internal class Pairing {
    private var meta: Envelope? = null
    private var started: Long? = null
    private var success: Pair<Long, Long>? = null

    @Synchronized fun metadata(value: Envelope): Envelope? {
        if (meta != null) throw InvalidContainer()
        meta = value
        return matched()
    }

    @Synchronized fun file(id: Long): Envelope? {
        if (started != null) throw InvalidContainer()
        started = id
        return matched()
    }

    @Synchronized fun completed(id: Long, transferred: Long): Envelope? {
        if (success != null) throw InvalidContainer()
        success = id to transferred
        return matched()
    }

    private fun matched(): Envelope? {
        val ids = listOfNotNull(meta?.payload, started, success?.first)
        if (ids.distinct().size > 1 || (success != null && meta != null && success?.second != meta?.size)) {
            throw InvalidContainer()
        }
        return meta?.takeIf { ids.size == 3 }
    }
}
