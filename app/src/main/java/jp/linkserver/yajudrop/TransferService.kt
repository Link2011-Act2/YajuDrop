package jp.linkserver.yajudrop

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import jp.linkserver.yajudrop.session.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class TransferService : Service() {
    companion object {
        const val RESULT_ID = 72
    }

    private val app get() = application as YajuDrop
    private val manager by lazy { getSystemService(NotificationManager::class.java) }
    private var monitor: Job? = null
    private var lock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "cancel") {
            app.cancel()
            if (!app.active) finish()
            return START_NOT_STICKY
        }
        val frame = app.frame.value
        if (frame == null || frame.phase.ended) {
            stopSelf()
            return START_NOT_STICKY
        }
        val type = if (frame.action == Action.SEND || frame.action == Action.RECEIVE)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        try {
            manager.createNotificationChannel(NotificationChannel("transfers", "転送と変換", NotificationManager.IMPORTANCE_LOW))
            startForeground(71, notification(frame), type)
            lock = getSystemService(PowerManager::class.java).newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "YajuDrop:transfer").apply { acquire(6L * 3600000) }
            monitor = app.scope.launch {
                while (isActive) {
                    delay(800)
                    app.frame.value?.let { manager.notify(71, notification(it)) }
                }
            }
            app.runPending {
                finish()
                val result = app.frame.value
                if (!app.visible && result != null && (result.phase == Phase.DONE || result.phase == Phase.FAILED)
                    && (android.os.Build.VERSION.SDK_INT < 33 ||
                        checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED)
                    && manager.areNotificationsEnabled()) {
                    val summary = NotificationCompat.Builder(this, "transfers")
                        .setSmallIcon(R.drawable.ic_drop)
                        .setContentTitle(result.status)
                        .setContentText(result.error ?: result.note ?: result.title)
                        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                        .setContentIntent(openApp()).setAutoCancel(true).build()
                    manager.notify(RESULT_ID, summary)
                }
            }
        } catch (_: Exception) {
            app.serviceFailure()
            finish()
        }
        return START_NOT_STICKY
    }

    private fun openApp() = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)

    private fun notification(frame: Frame): Notification {
        val cancel = PendingIntent.getService(this, 1, Intent(this, TransferService::class.java)
            .setAction("cancel"), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, "transfers")
            .setSmallIcon(R.drawable.ic_drop).setContentTitle(frame.status).setContentIntent(openApp())
            .setProgress(100, frame.percent, frame.total == 0L && !frame.finished)
            .setOngoing(true).setOnlyAlertOnce(true)
            .apply { if (frame.canCancel) addAction(0, "キャンセル", cancel) }.build()
    }

    private fun finish() {
        monitor?.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        app.cancel()
        finish()
    }

    override fun onDestroy() {
        monitor?.cancel()
        lock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }
}
