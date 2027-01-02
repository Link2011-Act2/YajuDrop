package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.BuildConfig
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

internal fun releaseChannel(version: String) = version.substringAfter('-', "Stable")
internal val isIntDev = releaseChannel(BuildConfig.VERSION_NAME) == "IntDev"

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
    val developerMode: Boolean = false,

    // In-memory overrides for UI and transport tests. Never restore hidden choices.
    val quickBackendForTest: QuickBackend = QuickBackend.AUTO,
    val theme: Appearance = Appearance.SYSTEM,
    val dynamic: Boolean = true,
    val reduced: Boolean = false,
    val route: Route = Route.LAN,
    val automatic: Boolean = true,
)

data class Record(
    val time: Long, val action: Action, val title: String, val count: Int, val peer: String?,
    val route: Route?, val saved: List<Saved>, val originalOnWire: Boolean,
) {
    // Keep the existing JSON array format without rebuilding every file entry on each append.
    internal val encoded by lazy {
        val files = JSONArray()
        saved.forEach {
            files.put(JSONObject().put("uri", it.uri.toString()).put("name", it.name).put("mime", it.mime))
        }
        JSONObject().put("time", time).put("action", action.name)
            .put("title", title).put("count", count).put("peer", peer)
            .put("route", route?.name).put("files", files).put("ordinary", originalOnWire).toString()
    }
}

class Preferences(private val context: Context) {
    private val prefs = context.getSharedPreferences("yajudrop", Context.MODE_PRIVATE)
    init {
        if (prefs.contains("quickBackend")) prefs.edit { remove("quickBackend") }
    }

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
        history = prefs.getBoolean("history", true),
        developerMode = isIntDev && prefs.getBoolean("developerMode", false),
        plainExternal = prefs.getBoolean("plainExternal", false),
        saveReceivedPng = prefs.getBoolean("saveReceivedPng", false),
    ))
    val records = MutableStateFlow<List<Record>>(emptyList())
    private var historyLoaded = false

    // Startup and the first completed transfer can race. Load once under the same
    // lock as appends and clears so a late read cannot overwrite either change.
    @Synchronized internal fun loadHistory() {
        if (historyLoaded) return
        records.value = readHistory()
        historyLoaded = true
    }

    private fun readHistory(): List<Record> = runCatching {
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
    }.getOrDefault(emptyList())

    fun refreshDeviceName() {
        options.value = options.value.copy(alias = readAlias())
    }

    fun update(value: Options) {
        val renamed = value.alias != options.value.alias
        options.value = if (isIntDev || !value.developerMode) value else value.copy(developerMode = false)
        prefs.edit {
            putString("preset", value.preset.id)
            putBoolean("plainExternal", value.plainExternal)
            if (renamed) putString("alias", value.alias)
            putBoolean("history", value.history)
            if (isIntDev) putBoolean("developerMode", value.developerMode)
            putBoolean("saveReceivedPng", value.saveReceivedPng)
            remove("retain")
            remove("quickShare")
        }
    }

    @Synchronized fun record(item: Record?) {
        if (item != null) loadHistory() else historyLoaded = true
        val list = if (item == null) emptyList() else (listOf(item) + records.value).take(100)
        val data = list.joinToString(",", "[", "]") { it.encoded }
        prefs.edit { putString("records", data) }
        records.value = list
    }
}
