package dev.autobridge.livemap

import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import dev.autobridge.R
import dev.autobridge.display.PerformanceMode
import dev.autobridge.logging.StructuredLog
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Holds the live map's MediaProjection in the foreground, as Android requires.
 *
 * Kept apart from [dev.autobridge.mirror.ProjectionService] because that one is the phone mirror as
 * a whole: starting it also opens the mirror on the car, binds Shizuku, dims the phone and drives
 * its rotation, none of which a map widget may do. Android runs one projection at a time, so
 * starting either ends the other through its own onStop, which both already handle.
 */
class LiveMapService : Service() {
    companion object {
        private const val TAG = "LiveMap"
        private const val CHANNEL = "autobridge_live_map"
        private const val NOTIFICATION_ID = 2111
        private const val ACTION_START = "dev.autobridge.action.START_LIVE_MAP"
        private const val ACTION_STOP = "dev.autobridge.action.STOP_LIVE_MAP"
        private const val EXTRA_CODE = "result_code"
        private const val EXTRA_DATA = "result_data"

        /** Set before the service starts: the screen that got the consent resumes first. */
        private var guard: LiveMapGuard? = null

        /** Starts a capture from the consent the user just gave; each consent works once. */
        fun start(context: Context, resultCode: Int, data: Intent) {
            LiveMapSession.requested()
            LiveMapPrompt.cancel(context)
            val app = context.applicationContext as Application
            guard?.stop()
            guard = LiveMapGuard(app) {
                LiveMapSession.failed(LiveMapError.WRONG_CONTENT)
                stop(app)
            }.apply { start() }
            runCatching {
                context.startForegroundService(
                    Intent(context, LiveMapService::class.java).setAction(ACTION_START)
                        .putExtra(EXTRA_CODE, resultCode).putExtra(EXTRA_DATA, data)
                )
            }.onFailure {
                StructuredLog.e(TAG, "service refused: $it")
                LiveMapSession.failed(LiveMapError.START_FAILED)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, LiveMapService::class.java))
        }
    }

    private var projection: MediaProjection? = null
    private val scope = MainScope()
    private val callback = object : MediaProjection.Callback() {
        // The chip in the status bar, the lock screen (Android 15 QPR1+), another capture starting.
        override fun onStop() {
            StructuredLog.i(TAG, "projection stopped by the system or the user")
            projection = null
            stopSelf()
        }
    }

    // Before Android 15 QPR1 the lock screen does not end a projection by itself.
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            StructuredLog.i(TAG, "screen off; stopping the capture")
            stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(
            this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        scope.launch { LiveMapSession.status.collect { guard?.onContentChanged() } }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_START && LiveMapFeature.isSupported) {
            if (!begin(intent)) stopSelf()
        } else {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    @RequiresApi(34)
    private fun begin(intent: Intent): Boolean {
        val data = IntentCompat.getParcelableExtra(intent, EXTRA_DATA, Intent::class.java)
        val code = intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED)
        val next = runCatching {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            checkNotNull(data) { "no consent" }
            checkNotNull(getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data))
        }.onFailure { StructuredLog.e(TAG, "no projection: $it") }.getOrNull()
        if (next == null) {
            LiveMapSession.failed(LiveMapError.START_FAILED)
            return false
        }
        letGo()
        projection = next
        next.registerCallback(callback, Handler(Looper.getMainLooper()))
        if (!LiveMapSession.begin(this, next, onLost = ::stopSelf)) {
            LiveMapSession.failed(LiveMapError.DISPLAY_FAILED)
            return false
        }
        PerformanceMode.acquire(this, "live_map")
        StructuredLog.i(TAG, "capture started")
        return true
    }

    private fun letGo() {
        val old = projection ?: return
        projection = null
        LiveMapSession.release()
        old.unregisterCallback(callback)
        runCatching { old.stop() }
    }

    override fun onDestroy() {
        unregisterReceiver(screenOff)
        scope.cancel()
        guard?.stop()
        guard = null
        letGo()
        LiveMapSession.ended()
        PerformanceMode.release("live_map")
        super.onDestroy()
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.live_map_title), NotificationManager.IMPORTANCE_LOW)
        )
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, LiveMapActivity.intent(this), flags)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, LiveMapService::class.java).setAction(ACTION_STOP), flags
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile_mirror)
            .setContentTitle(getString(R.string.live_map_title))
            .setContentText(getString(R.string.live_map_notification_text))
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, getString(R.string.live_map_stop), stop).build())
            .setOngoing(true)
            .build()
    }
}
