package jp.linkserver.yajudrop.session

import android.content.Context
import android.os.Build
import androidx.core.content.edit
import androidx.core.net.toUri
import jp.linkserver.yajudrop.data.Preset
import jp.linkserver.yajudrop.data.Saved
import jp.linkserver.yajudrop.data.aliasInput
import jp.linkserver.yajudrop.transfer.Route
import jp.linkserver.yajudrop.transfer.displayName
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class Appearance(val label: String) { SYSTEM("システムに合わせる"), LIGHT("ライト"), DARK("ダーク") }

data class Options(
    val preset: Preset = Preset.YAJU,
    val theme: Appearance = Appearance.SYSTEM,
    val dynamic: Boolean = true,
    val reduced: Boolean = false,
    val alias: String = Build.MODEL.aliasInput().displayName(),
    val route: Route = Route.LAN,
    val history: Boolean = true,
    val retainPng: Boolean = false,
    val quickShare: Boolean = false,
) {
    val routes get() = Route.entries.filter { it != Route.QUICK_SHARE || quickShare }
}

data class Record(
    val time: Long, val action: Action, val title: String, val count: Int, val peer: String?,
    val route: Route?, val saved: List<Saved>, val originalOnWire: Boolean,
)

class Preferences(context: Context) {
    private val prefs = context.getSharedPreferences("yajudrop", Context.MODE_PRIVATE)
    val options = MutableStateFlow(Options(
        preset = Preset.find(prefs.getString("preset", null)) ?: Preset.YAJU,
        theme = Appearance.entries.firstOrNull { it.name == prefs.getString("theme", null) } ?: Appearance.SYSTEM,
        dynamic = prefs.getBoolean("dynamic", true),
        reduced = prefs.getBoolean("reduced", false),
        alias = (prefs.getString("alias", null) ?: Build.MODEL).aliasInput().displayName(),
        route = Route.entries.firstOrNull { route ->
            route.name == prefs.getString("route", null) &&
                (route != Route.QUICK_SHARE || prefs.getBoolean("quickShare", false))
        } ?: Route.LAN,
        history = prefs.getBoolean("history", true),
        retainPng = prefs.getBoolean("retain", false),
        quickShare = prefs.getBoolean("quickShare", false),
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

    fun update(requested: Options) {
        val value = if (requested.route in requested.routes) requested else requested.copy(route = Route.LAN)
        options.value = value
        prefs.edit {
            putString("preset", value.preset.id)
            putString("theme", value.theme.name)
            putBoolean("dynamic", value.dynamic)
            putBoolean("reduced", value.reduced)
            putString("alias", value.alias)
            putString("route", value.route.name)
            putBoolean("history", value.history)
            putBoolean("retain", value.retainPng)
            putBoolean("quickShare", value.quickShare)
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
