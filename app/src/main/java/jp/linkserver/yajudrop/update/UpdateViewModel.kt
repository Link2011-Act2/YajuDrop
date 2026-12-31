package jp.linkserver.yajudrop.update

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.core.content.edit
import jp.linkserver.goldy.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Goldy owns the catalog and ignored versions. Closing a banner only hides that banner. */
internal class UpdateViewModel(app: Application, private val goldy: Goldy) : AndroidViewModel(app) {
    constructor(app: Application) : this(app, Goldy.create(app, updateConfig))

    private val prefs = app.getSharedPreferences("goldy_host_updates", Context.MODE_PRIVATE)
    private val hidden = MutableStateFlow(prefs.getString("hidden_banner_tag", null))
    val state = combine(goldy.state, hidden) { current, tag ->
        if (tag != null && tag == current.notificationUpdate?.release?.tag) current.copy(showBanner = false)
        else current
    }.stateIn(viewModelScope, SharingStarted.Eagerly, GoldyState())

    private var checking: Job? = null
    private var lastAttempt: Long? = null

    fun check(trigger: CheckTrigger = CheckTrigger.Manual) {
        if (checking?.isActive == true) return
        val now = SystemClock.elapsedRealtime()
        // Avoid repeated failed requests on rapid foreground changes. Goldy handles the normal interval.
        if (trigger == CheckTrigger.Automatic && lastAttempt?.let { now - it < 60_000 } == true) return
        lastAttempt = now
        checking = viewModelScope.launch { goldy.check(trigger) }
    }

    fun hideBanner() {
        val tag = state.value.notificationUpdate?.release?.tag ?: return
        hidden.value = tag
        prefs.edit { putString("hidden_banner_tag", tag) }
        viewModelScope.launch { goldy.hideBanner() }
    }

    fun ignoreVersion(tag: String) {
        viewModelScope.launch { goldy.ignoreVersion(tag) }
    }
}
