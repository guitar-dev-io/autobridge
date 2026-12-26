package dev.autobridge.navigation.route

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
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Keeps GPS running while a trip is guided, so turning the phone's screen off does not stop it. */
class NativeNavigationService : Service() {
    private val scope = MainScope()
    private var holding = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            NativeNavigation.stop()
            stopSelf()
            return START_NOT_STICKY
        }
        runCatching {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        }.onFailure {
            Log.w("AutoBridgeRoute", "cannot run in the foreground", it)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!holding) {
            holding = true
            LocationFeed.acquire(this)
            // Notices a GPS that has gone quiet, which by its nature sends no event.
            scope.launch {
                while (isActive) {
                    delay(TICK_MS)
                    NativeNavigation.session.tick()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        if (holding) LocationFeed.release(this)
        holding = false
        super.onDestroy()
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.route_channel), NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, NativeNavigationService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, NativeNavigationActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_menu_navigation)
            .setContentTitle(getString(R.string.route_running))
            .setContentText(NativeNavigation.session.state.value.destination?.label)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.route_stop), stop).build())
            .build()
    }

    private companion object {
        const val CHANNEL = "autobridge_route"
        const val NOTIFICATION_ID = 4107
        const val ACTION_STOP = "dev.autobridge.route.STOP"
        const val TICK_MS = 2_000L
    }
}
