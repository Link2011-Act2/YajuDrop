package jp.linkserver.yajudrop.session

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** The last finished measurement. It may differ from the correction in use. */
internal data class CalibrationReport(
    val before: Int,
    val after: Int,
    val complete: Boolean,
    val layout: SpeakerLayout? = null,
    val localIndex: Int = 0,
    val time: Long = System.currentTimeMillis(),
) {
    init {
        require(before in 0..2 * SpeakerTest.LIMIT && after in 0..2 * SpeakerTest.LIMIT)
        require(layout == null || localIndex in layout.names.indices)
    }

    // Use the same displayed tenths for the gain and the decision to save.
    val beforeMs = (before * 10000.0 / SpeakerClock.RATE).roundToInt() / 10.0
    val afterMs = (after * 10000.0 / SpeakerClock.RATE).roundToInt() / 10.0
    val improved get() = beforeMs > afterMs

    fun encode() = JSONObject().apply {
        put("time", time)
        put("before", before)
        put("after", after)
        put("complete", complete)
        put("local", localIndex)
        if (layout != null) {
            put("names", JSONArray(layout.names))
            put("ranges", JSONArray(layout.ranges))
        }
    }.toString()

    companion object {
        fun decode(value: String?): CalibrationReport? {
            if (value == null) return null
            return runCatching {
                val data = JSONObject(value)
                val layout = if (data.has("names")) {
                    val names = data.getJSONArray("names")
                    val ranges = data.getJSONArray("ranges")
                    SpeakerLayout(List(names.length(), names::getString), List(ranges.length(), ranges::getInt))
                } else null
                CalibrationReport(data.getInt("before"), data.getInt("after"), data.getBoolean("complete"),
                    layout, data.getInt("local"), data.getLong("time"))
            }.getOrNull()
        }
    }
}
