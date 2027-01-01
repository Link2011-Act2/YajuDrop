package jp.linkserver.yajudrop

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.IntentCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import jp.linkserver.goldy.CheckTrigger
import jp.linkserver.yajudrop.update.ApkUpdateProfile
import jp.linkserver.yajudrop.update.UpdateDownloadViewModel
import jp.linkserver.yajudrop.update.UpdateViewModel
import jp.linkserver.yajudrop.ui.YajuApp

class MainActivity : ComponentActivity() {
    internal val updates by viewModels<UpdateViewModel>()
    internal val updateDownload by viewModels<UpdateDownloadViewModel>()
    internal val openUpdate = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) handleIntent(intent)
        setContent { YajuApp(application as YajuDrop, this) }
    }

    internal val openSend = mutableStateOf(false)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        if (intent.action == ApkUpdateProfile.ACTION_VIEW_TRANSFER) {
            openUpdate.value = true
            return
        }
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        val app = application as YajuDrop
        if (app.active || app.hub.incoming.value != null) {
            Toast.makeText(this, getString(R.string.share_busy), Toast.LENGTH_SHORT).show()
            return
        }
        val clip = runCatching { intent.sharedItems() }.getOrNull()
        if (clip == null) {
            Toast.makeText(this, getString(R.string.share_unreadable), Toast.LENGTH_SHORT).show()
            return
        }
        if (app.frame.value?.awaitingCopy != true) app.dismiss()
        app.clearSelection()
        app.paste(clip, getString(R.string.share_unreadable))
        openUpdate.value = false
        openSend.value = true
    }

    override fun onStart() {
        super.onStart()
        val app = application as YajuDrop
        app.prefs.refreshDeviceName()
        app.visible = true
        updates.check(CheckTrigger.Automatic)
        getSystemService(android.app.NotificationManager::class.java).cancel(TransferService.RESULT_ID)
    }

    override fun onStop() {
        super.onStop()
        val app = application as YajuDrop
        if (!isChangingConfigurations) {
            app.visible = false
            app.hub.onBackground(app.frame.value)
        }
    }
}

// Android often mirrors EXTRA_STREAM in ClipData. Read only one representation.
internal fun Intent.sharedItems(): ClipData? {
    val streams = when {
        !hasExtra(Intent.EXTRA_STREAM) -> null
        action == Intent.ACTION_SEND_MULTIPLE ->
            requireNotNull(IntentCompat.getParcelableArrayListExtra(this, Intent.EXTRA_STREAM, Uri::class.java))
        else -> listOf(requireNotNull(IntentCompat.getParcelableExtra(this, Intent.EXTRA_STREAM, Uri::class.java)))
    }
    val clip = clipData
    val count = streams?.size ?: clip?.itemCount ?: 1
    require(count in 1..jp.linkserver.yajudrop.container.MAX_FILES)
    fun item(i: Int): ClipData.Item {
        val uri = streams?.get(i) ?: clip?.getItemAt(i)?.uri
        if (uri != null) {
            require(uri.scheme == "content")
            return ClipData.Item(uri)
        }
        val text = clip?.getItemAt(i)?.text ?: if (count == 1) getCharSequenceExtra(Intent.EXTRA_TEXT) else null
        require(!text.isNullOrBlank())
        return ClipData.Item(text.toString())
    }
    return ClipData(null, arrayOf(type ?: "*/*"), item(0)).apply {
        for (i in 1 until count) addItem(item(i))
    }
}
