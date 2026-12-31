package jp.linkserver.yajudrop

import androidx.annotation.StringRes
import android.app.*
import android.content.Context
import jp.linkserver.yajudrop.transfer.Route
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import jp.linkserver.yajudrop.session.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Only these values are rendered by Android. Keep bitmaps and file names out of the notification flow. */
internal data class TransferNotice(
    @get:StringRes val titleRes: Int, val percent: Int, val indeterminate: Boolean, val canCancel: Boolean,
    val transport: Route?,
) {
    constructor(frame: Frame, comparing: Boolean = frame.pairingCode != null, enteringPin: Boolean = false) : this(
        when {
            frame.phase.connecting && comparing -> R.string.compare_pin
            frame.phase.connecting && enteringPin -> R.string.pin_required
            else -> frame.statusRes
        },
        frame.percent, frame.total == 0L && !frame.finished, frame.canCancel,
        frame.route?.takeIf { frame.phase == Phase.TRANSFER },
    )

    fun detail(context: Context): String? = when {
        indeterminate -> transport?.let { context.getString(it.titleRes) }
        transport != null -> context.getString(R.string.notification_progress, context.getString(transport.titleRes), percent)
        else -> context.getString(R.string.progress_percent, percent)
    }
}

class TransferService : Service() {
    companion object {
        internal const val PROGRESS_ID = 71
        const val RESULT_ID = 72
    }

    private val app get() = application as YajuDrop
    private val manager by lazy { getSystemService(NotificationManager::class.java) }
    private var monitor: Job? = null
    private var lock: PowerManager.WakeLock? = null
    private var cancelKey: String? = null
    private var cancelAction: PendingIntent? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "cancel") {
            // A tap can still be in flight when the next transfer starts.
            if (cancelKey != null && intent.getStringExtra("session") == cancelKey) app.cancel()
            if (monitor == null && !app.active) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (monitor?.isActive == true) return START_NOT_STICKY
        val frame = app.frame.value
        if (frame == null || frame.phase.ended) {
            stopSelf()
            return START_NOT_STICKY
        }
        val type = if (frame.action == Action.SEND || frame.action == Action.RECEIVE)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        try {
            manager.createNotificationChannel(NotificationChannel("transfers", getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW))
            val initial = TransferNotice(frame)
            cancelKey = java.util.UUID.randomUUID().toString()
            cancelAction = PendingIntent.getService(this, 1, Intent(this, TransferService::class.java)
                .setAction("cancel").putExtra("session", cancelKey),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
            startForeground(PROGRESS_ID, notification(initial), type)
            lock = getSystemService(PowerManager::class.java).newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "YajuDrop:transfer").apply {
                setReferenceCounted(false)
                acquire(6L * 3600000)
            }
            monitor = app.scope.launch {
                // An unchanged percentage during a long transfer needs no timer or Binder call.
                var shown = initial
                combine(app.frame.filterNotNull(), app.pin) { current, pin ->
                    if (current.phase.ended) null
                    else TransferNotice(current, enteringPin = pin != null)
                }.takeWhile { it != null }.filterNotNull().distinctUntilChanged().conflate()
                    .collect { next ->
                        if (shown != next) {
                            manager.notify(PROGRESS_ID, notification(next))
                            shown = next
                        }
                        delay(800)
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
                        .setContentTitle(getString(result.statusRes))
                        .setContentText(result.error ?: result.note ?: result.title)
                        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                        .setContentIntent(openApp()).setAutoCancel(true)
                    result.saved.singleOrNull()?.let { file ->
                        val label = getString(R.string.open_file)
                        val chooser = Intent.createChooser(file.viewIntent(), label)
                        val open = PendingIntent.getActivity(this, RESULT_ID, chooser,
                            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
                        summary.addAction(0, label, open)
                    }
                    manager.notify(RESULT_ID, summary.build())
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

    private fun notification(notice: TransferNotice): Notification {
        return NotificationCompat.Builder(this, "transfers")
            .setSmallIcon(R.drawable.ic_drop).setContentTitle(getString(notice.titleRes)).setContentIntent(openApp())
            .setCategory(NotificationCompat.CATEGORY_PROGRESS).setContentText(notice.detail(this))
            .apply {
                // The sender may need to return immediately to compare the pairing code.
                if (app.frame.value?.route != null) {
                    setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                }
            }
            .setProgress(100, notice.percent, notice.indeterminate)
            .setOngoing(true).setOnlyAlertOnce(true)
            .apply { if (notice.canCancel) addAction(0, getString(R.string.cancel), cancelAction) }.build()
    }

    private fun releaseMonitor() {
        cancelKey = null
        cancelAction?.cancel()
        cancelAction = null
        monitor?.cancel()
        monitor = null
        lock?.takeIf { it.isHeld }?.release()
        lock = null
    }

    private fun finish() {
        releaseMonitor()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        app.cancel()
        finish()
    }

    override fun onDestroy() {
        releaseMonitor()
        super.onDestroy()
    }
}
