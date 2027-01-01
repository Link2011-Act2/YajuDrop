package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.R
import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.core.content.edit
import androidx.core.net.toUri
import jp.linkserver.yajudrop.data.Preset
import jp.linkserver.yajudrop.data.Saved
import jp.linkserver.yajudrop.data.aliasInput
import jp.linkserver.yajudrop.transfer.Route
import jp.linkserver.yajudrop.transfer.displayName
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class Appearance { SYSTEM, LIGHT, DARK }
enum class QuickBackend { AUTO, GOOGLE, INDEPENDENT }

internal fun deviceAlias(saved: String?, model: String, readDeviceName: () -> String?): String {
    val custom = saved.orEmpty().aliasInput().displayName()
    if (custom.isNotEmpty()) return custom
    val systemName = try {
        readDeviceName()
    } catch (_: RuntimeException) {
        null
    }
    return systemName.orEmpty().aliasInput().displayName().ifEmpty { model.aliasInput().displayName() }
}

data class Options(
    val preset: Preset = Preset.YAJU,
    val alias: String,
    val history: Boolean = true,
    val saveReceivedPng: Boolean = false,
    val plainExternal: Boolean = false,
    val quickBackend: QuickBackend = QuickBackend.AUTO,

    // In-memory overrides for UI and transport tests. Never restore hidden choices.
    val theme: Appearance = Appearance.SYSTEM,
    val dynamic: Boolean = true,
    val reduced: Boolean = false,
    val route: Route = Route.LAN,
    val automatic: Boolean = true,
)

data class Record(
    val time: Long, val action: Action, val title: String, val count: Int, val peer: String?,
    val route: Route?, val saved: List<Saved>, val originalOnWire: Boolean,
)

class Preferences(private val context: Context) {
    private val prefs = context.getSharedPreferences("yajudrop", Context.MODE_PRIVATE)
    private val playedLogoMovie = MutableStateFlow(prefs.getBoolean("playedLogoMovie", false))
    internal val calibrationUnlocked = playedLogoMovie.asStateFlow()

    internal fun unlockCalibration() {
        if (playedLogoMovie.value) return
        prefs.edit { putBoolean("playedLogoMovie", true) }
        playedLogoMovie.value = true
    }

    // Signed 48 kHz frames. Only the internal speaker path uses this value.
    internal val speakerCorrection = MutableStateFlow(prefs.getInt("speakerFrames", 0))

    internal val lastCalibration = MutableStateFlow(CalibrationReport.decode(prefs.getString("lastCalibration", null)))

    internal fun saveCalibration(report: CalibrationReport, frames: Int) {
        require(frames in -SpeakerTest.LIMIT..SpeakerTest.LIMIT)
        prefs.edit {
            putString("lastCalibration", report.encode())
            if (report.improved) putInt("speakerFrames", frames)
        }
        if (report.improved) speakerCorrection.value = frames
        lastCalibration.value = report
    }

    internal fun resetSpeakerCorrection() {
        prefs.edit {
            remove("speakerFrames")
            remove("lastCalibration")
        }
        speakerCorrection.value = 0
        lastCalibration.value = null
    }

    private fun readAlias() = deviceAlias(prefs.getString("alias", null), Build.MODEL) {
        Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
    }.ifEmpty { context.getString(R.string.device_unnamed) }

    val options = MutableStateFlow(Options(
        preset = Preset.find(prefs.getString("preset", null)) ?: Preset.YAJU,
        alias = readAlias(),
        quickBackend = QuickBackend.entries.firstOrNull { it.name == prefs.getString("quickBackend", null) }
            ?: QuickBackend.AUTO,
        history = prefs.getBoolean("history", true),
        plainExternal = prefs.getBoolean("plainExternal", false),
        saveReceivedPng = prefs.getBoolean("saveReceivedPng", false),
    ))
    val records = MutableStateFlow(runCatching {
        val data = JSONArray(prefs.getString("records", "[]"))
        List(data.length()) { i ->
            val row = data.getJSONObject(i)
            val files = row.getJSONArray("files")
            Record(row.getLong("time"), Action.valueOf(row.getString("action")), row.getString("title"),
                row.getInt("count"), row.optString("peer").ifEmpty { null },
                Route.entries.firstOrNull { it.name == row.optString("route") },
                List(files.length()) { j ->
                    val f = files.getJSONObject(j)
                    Saved(f.getString("uri").toUri(), f.getString("name"), f.getString("mime"))
                }, row.optBoolean("ordinary"))
        }
    }.getOrDefault(emptyList()))

    fun refreshDeviceName() {
        options.value = options.value.copy(alias = readAlias())
    }

    fun update(value: Options) {
        val renamed = value.alias != options.value.alias
        options.value = value
        prefs.edit {
            putString("preset", value.preset.id)
            putBoolean("plainExternal", value.plainExternal)
            if (renamed) putString("alias", value.alias)
            putBoolean("history", value.history)
            putString("quickBackend", value.quickBackend.name)
            putBoolean("saveReceivedPng", value.saveReceivedPng)
            remove("retain")
            remove("quickShare")
        }
    }

    @Synchronized fun record(item: Record?) {
        val list = if (item == null) emptyList() else (listOf(item) + records.value).take(100)
        val data = JSONArray()
        list.forEach { row ->
            val files = JSONArray()
            row.saved.forEach {
                files.put(JSONObject().put("uri", it.uri).put("name", it.name).put("mime", it.mime))
            }
            data.put(JSONObject().put("time", row.time).put("action", row.action.name)
                .put("title", row.title).put("count", row.count).put("peer", row.peer)
                .put("route", row.route?.name).put("files", files).put("ordinary", row.originalOnWire))
        }
        prefs.edit { putString("records", data.toString()) }
        records.value = list
    }
}
