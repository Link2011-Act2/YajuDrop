package jp.linkserver.yajudrop

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import jp.linkserver.yajudrop.ui.YajuApp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { YajuApp(application as YajuDrop, this) }
    }

    override fun onStart() {
        super.onStart()
        (application as YajuDrop).visible = true
        getSystemService(android.app.NotificationManager::class.java).cancel(TransferService.RESULT_ID)
    }

    override fun onStop() {
        super.onStop()
        val app = application as YajuDrop
        if (!isChangingConfigurations) {
            app.visible = false
            app.hub.onBackground(app.frame.value?.action)
        }
    }
}
