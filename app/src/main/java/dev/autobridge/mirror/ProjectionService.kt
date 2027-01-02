package dev.autobridge.mirror

import android.app.Activity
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
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import dev.autobridge.MainActivity
import dev.autobridge.R
import dev.autobridge.apps.AppRotationController
import dev.autobridge.apps.QuickAppLauncher
import dev.autobridge.car.CarConnectionMonitor
import dev.autobridge.car.ConnectionTimeline
import dev.autobridge.display.MirrorDiagnostics
import dev.autobridge.display.PerformanceMode
import dev.autobridge.display.MirrorOrientationController
import dev.autobridge.display.OrientationMonitor
import dev.autobridge.display.ScreenPowerController
import dev.autobridge.logging.StructuredLog
import dev.autobridge.input.ShizukuInputBackend
import dev.autobridge.remote.CarScreenController
import dev.autobridge.settings.MirrorSettings
import dev.autobridge.settings.SettingsStore

class ProjectionService : Service() {
    enum class SessionState { IDLE, STARTING, READY, ERROR }

    companion object {
        private const val TAG = "AutoBridgeProjection"
        private const val CHANNEL_ID = "autobridge_projection"
        private const val NOTIFICATION_ID = 2107
        private const val ACTION_START = "dev.autobridge.action.START_PROJECTION"
        private const val ACTION_STOP = "dev.autobridge.action.STOP_PROJECTION"
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"
        private const val SURFACE_DISCONNECT_GRACE_MS = 2_000L
        private val mainHandler = Handler(Looper.getMainLooper())
        private var pendingDisconnectStop: Runnable? = null

        /** Why the next projection release happens, for [ConnectionTimeline]; consumed by releaseProjection. */
        @Volatile
        private var nextStopReason: String? = null

        @Volatile
        var sessionState: SessionState = SessionState.IDLE
            private set

        @Volatile
        var lastErrorMessage: String? = null
            private set

        fun onCarSurfaceConnected() {
            pendingDisconnectStop?.let(mainHandler::removeCallbacks)
            pendingDisconnectStop = null
        }

        /** The car surface went away; on its own that may only be the driver switching apps. */
        fun onCarSurfaceDisconnected(context: Context) = scheduleDisconnectCheck(context)

        /** The Android Auto host reports the car connection is gone. */
        fun onCarHostDisconnected(context: Context) = scheduleDisconnectCheck(context)

        /** The car is back before the grace period ran out; nothing to stop. */
        fun onCarHostConnected() {
            pendingDisconnectStop?.let(mainHandler::removeCallbacks)
            pendingDisconnectStop = null
        }

        /**
         * Re-checks after [SURFACE_DISCONNECT_GRACE_MS] so a brief flap does not end the session;
         * [DisconnectStopPolicy] decides from the state at that moment.
         */
        private fun scheduleDisconnectCheck(context: Context) {
            pendingDisconnectStop?.let(mainHandler::removeCallbacks)
            pendingDisconnectStop = null
            if (!MirrorSettings.stopOnDisconnect) return

            val appContext = context.applicationContext
            val stopRunnable = Runnable {
                pendingDisconnectStop = null
                val reason = DisconnectStopPolicy.decide(
                    stopOnDisconnect = MirrorSettings.stopOnDisconnect,
                    sessionIdle = sessionState == SessionState.IDLE,
                    hostSignalKnown = CarConnectionMonitor.hostSignalKnown,
                    hostConnected = CarConnectionMonitor.isHostConnected,
                    surfaceReady = MirrorCoordinator.isCarSurfaceReady
                ) ?: return@Runnable
                StructuredLog.i(TAG, "Android Auto disconnected (${reason.label}); stopping projection")
                stop(appContext, reason = reason.label)
            }
            pendingDisconnectStop = stopRunnable
            mainHandler.postDelayed(stopRunnable, SURFACE_DISCONNECT_GRACE_MS)
        }

        fun refreshScreenPowerPolicy(context: Context) {
            if (sessionState == SessionState.READY && MirrorCoordinator.isProjectionReady) {
                ScreenPowerController.start(
                    context,
                    preventScreenSleep = MirrorSettings.preventScreenSleep,
                    autoDimDelay = MirrorSettings.autoDimDelay
                )
            }
        }

        fun onMirrorBindingFailed(context: Context, message: String) {
            if (sessionState == SessionState.IDLE) return
            nextStopReason = "bind_failed"
            markError(IllegalStateException(message))
            ScreenPowerController.stop()
            MirrorSettings.preferredFps = null
            MirrorCoordinator.stopProjection()
            context.stopService(Intent(context, ProjectionService::class.java))
        }

        fun start(context: Context, resultCode: Int, data: Intent): Boolean {
            pendingDisconnectStop?.let(mainHandler::removeCallbacks)
            pendingDisconnectStop = null
            QuickAppLauncher.resetAutoLaunchSession()
            sessionState = SessionState.STARTING
            lastErrorMessage = null
            val intent = Intent(context, ProjectionService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            return runCatching {
                context.startForegroundService(intent)
                true
            }.getOrElse { error ->
                markError(error)
                false
            }
        }

        fun stop(context: Context, reason: String = "app") {
            nextStopReason = reason
            pendingDisconnectStop?.let(mainHandler::removeCallbacks)
            pendingDisconnectStop = null
            ScreenPowerController.stop()
            MirrorSettings.preferredFps = null
            context.stopService(Intent(context, ProjectionService::class.java))
            sessionState = SessionState.IDLE
            lastErrorMessage = null
        }

        private fun markReady() {
            sessionState = SessionState.READY
            lastErrorMessage = null
        }

        private fun markIdle() {
            sessionState = SessionState.IDLE
            lastErrorMessage = null
        }

        private fun markError(error: Throwable) {
            sessionState = SessionState.ERROR
            lastErrorMessage = error.message ?: error.javaClass.simpleName
        }
    }

    private var projection: MediaProjection? = null

    /**
     * Android 15 QPR1 and later end the projection themselves when the phone locks; Android 14 and
     * 15.0 leave it running behind the lock screen. The panel-off option does not reach here: it
     * darkens the panel without putting the phone to sleep.
     */
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (projection == null) return
            StructuredLog.i(TAG, "Screen off; stopping projection")
            // "system": Car setup then says the capture was ended by the screen locking.
            nextStopReason = "system"
            markIdle()
            stopProjectionAndSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        SettingsStore.restore(this)
        createNotificationChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ContextCompat.registerReceiver(
                this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                nextStopReason = "notification"
                markIdle()
                stopProjectionAndSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                try {
                    startProjection(intent)
                } catch (error: RuntimeException) {
                    nextStopReason = "start_failed"
                    markError(error)
                    StructuredLog.e(TAG, "Projection startup failed; fresh consent required: ${error.message}")
                    stopProjectionAndSelf()
                }
            }
            else -> {
                markIdle()
                stopProjectionAndSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startProjection(intent: Intent) {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Int.MIN_VALUE)
        @Suppress("DEPRECATION")
        val resultData = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            val error = IllegalArgumentException("Missing MediaProjection consent result")
            markError(error)
            Log.e(TAG, error.message, error)
            stopProjectionAndSelf()
            return
        }

        MirrorDiagnostics.record("consent_received")
        startAsProjectionForegroundService()

        nextStopReason = "restarted"
        releaseProjection()

        val manager = getSystemService(MediaProjectionManager::class.java)
        val newProjection = manager.getMediaProjection(resultCode, resultData)
            ?: error("No projection returned for consent")
        projection = newProjection
        MirrorOrientationController.onProjectionStarted(this)

        newProjection.registerCallback(object : MediaProjection.Callback() {
            override fun onCapturedContentResize(width: Int, height: Int) {
                if (projection !== newProjection) return
                MirrorCoordinator.onCapturedContentResize(width, height)
            }

            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                if (projection !== newProjection) return
                MirrorCoordinator.onCapturedContentVisibilityChanged(isVisible)
            }

            override fun onStop() {
                if (projection !== newProjection) return
                StructuredLog.i(TAG, "MediaProjection stopped by system/user")
                // The release below sees no projection and records nothing, so this is the one record.
                ConnectionTimeline.record(ConnectionTimeline.Kind.PROJECTION_STOPPED, "reason=system")
                PerformanceMode.release("projection")
                projection = null
                MirrorSettings.preferredFps = null
                ScreenPowerController.stop()
                MirrorCoordinator.stopProjection()
                ShizukuInputBackend.unbind(this@ProjectionService)
                restoreRotationAfterProjectionStop()
                if (sessionState != SessionState.ERROR) markIdle()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }, null)

        val projectionAttached = MirrorCoordinator.attachProjection(this, newProjection)
        if (!projectionAttached) {
            nextStopReason = "display_failed"
            markError(IllegalStateException("Could not create the mirror virtual display"))
            StructuredLog.e(TAG, "Projection attached but mirror virtual display creation failed")
            stopProjectionAndSelf()
            return
        }
        if (ShizukuInputBackend.isPermissionGranted) ShizukuInputBackend.bind(this)
        ShizukuInputBackend.prepareTouch()
        OrientationMonitor.start(this)
        ScreenPowerController.start(
            this,
            preventScreenSleep = MirrorSettings.preventScreenSleep,
            autoDimDelay = MirrorSettings.autoDimDelay
        )
        markReady()
        ConnectionTimeline.record(ConnectionTimeline.Kind.PROJECTION_STARTED)
        PerformanceMode.acquire(this, "projection")
        if (MirrorCoordinator.isMirroring) {
            QuickAppLauncher.autoLaunchLastSession(this)
        }
        // Mirroring was just asked for on the phone: show it, instead of leaving the car on Home
        // until someone finds Menu > Mirror > Start.
        CarScreenController.host()?.pushMirror()
        StructuredLog.i(TAG, "MediaProjection session ready")
    }

    private fun startAsProjectionForegroundService() {
        val notification = buildNotification()
        startForeground(
            NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ProjectionService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(dev.autobridge.R.drawable.ic_tile_mirror)
            .setContentTitle(getString(R.string.projection_notification_title))
            .setContentText(getString(R.string.projection_notification_text))
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(
                    null, getString(R.string.projection_notification_stop), stopIntent
                ).build()
            )
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.projection_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
        )
    }

    private fun releaseProjection() {
        val old = projection
        projection = null
        val reason = nextStopReason
        nextStopReason = null
        if (old != null) {
            ConnectionTimeline.record(ConnectionTimeline.Kind.PROJECTION_STOPPED, "reason=${reason ?: "service_stopped"}")
            PerformanceMode.release("projection")
        }
        ScreenPowerController.stop()
        // Restore privileged state before dropping the Shizuku binder. This is deliberately
        // repeated after ScreenPowerController.stop() so a raw pointer stream cannot remain held
        // if a backend teardown races with projection cleanup.
        ShizukuInputBackend.restorePanelPower()
        ShizukuInputBackend.cancelRealTouch()
        pendingDisconnectStop?.let(mainHandler::removeCallbacks)
        pendingDisconnectStop = null
        MirrorCoordinator.stopProjection()
        ShizukuInputBackend.unbind(this)
        restoreRotationAfterProjectionStop()
        runCatching { old?.stop() }
    }

    private fun restoreRotationAfterProjectionStop() {
        OrientationMonitor.stop()
        AppRotationController.restore(this)
        MirrorOrientationController.onProjectionStopped(this)
    }

    private fun stopProjectionAndSelf() {
        MirrorSettings.preferredFps = null
        releaseProjection()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) unregisterReceiver(screenOff)
        releaseProjection()
        if (sessionState != SessionState.ERROR) markIdle()
        // The car keeps showing the last frame it was given, so a stopped mirror looks frozen until
        // its screen goes. Every way of stopping ends here; a restart keeps the service and the screen.
        CarScreenController.host()?.closeMirror()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
