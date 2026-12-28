package dev.autobridge.navigation.offline

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import dev.autobridge.R
import dev.autobridge.i18n.AppLocale
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Keeps a region download running with the app in the background, and shows how far it is. */
class OfflineDownloadService : Service() {
    private val scope = MainScope()
    private var watching = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PAUSE) OfflineRegions.pauseAll()
        runCatching {
            startForeground(NOTIFICATION_ID, notification(null), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        }.onFailure {
            Log.w("AutoBridgeOffline", "cannot run in the foreground", it)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!watching) {
            watching = true
            val manager = getSystemService(NotificationManager::class.java)
            scope.launch {
                OfflineRegions.state.map { state ->
                    val percent = (state.busy?.second as? PackageWork.Running)?.percent
                    val pending = state.work.values.any { it !is PackageWork.Paused && it !is PackageWork.Failed }
                    pending to percent
                }.distinctUntilChanged().collect { (pending, percent) ->
                    if (pending) manager.notify(NOTIFICATION_ID, notification(percent)) else stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15 gives this kind of service six hours a day. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        OfflineRegions.pauseAll()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(percent: Int?): Notification {
        val texts = AppLocale.rebase(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, texts.getString(R.string.offline_title), NotificationManager.IMPORTANCE_LOW)
        )
        val pause = PendingIntent.getService(this, 1,
            Intent(this, OfflineDownloadService::class.java).setAction(ACTION_PAUSE), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 1, OfflineMapsActivity.intent(this), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_menu_navigation)
            .setContentTitle(texts.getString(R.string.offline_downloading))
            .setProgress(100, percent ?: 0, percent == null)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, texts.getString(R.string.offline_pause), pause).build())
            .build()
    }

    private companion object {
        const val CHANNEL = "autobridge_offline"
        const val NOTIFICATION_ID = 4108
        const val ACTION_PAUSE = "dev.autobridge.offline.PAUSE"
    }
}
