package dev.autobridge.duoscreen.system

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import dev.autobridge.duoscreen.DuoLog

/**
 * Keeps AutoBridge running while the user is in Settings for the pairing code. Without it, phones
 * that freeze background apps at once (HyperOS) stop the search for the pairing dialog, and can stop
 * the work that follows the pairing.
 *
 * It does nothing itself: it runs under [DuoScreenAdbPairing]'s notification. Android ends a short
 * service after about three minutes; the notification then stays, and sending a code starts this
 * again.
 */
class DuoScreenAdbPairingService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = DuoScreenAdbPairing.current
        if (notification == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    DuoScreenAdbPairing.NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE,
                )
            } else {
                startForeground(DuoScreenAdbPairing.NOTIFICATION_ID, notification)
            }
        }.onFailure {
            DuoLog.w(TAG, "Could not keep running for pairing", it)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    companion object {
        private const val TAG = "AutoBridgeDuoAdbPair"

        /** Best effort: refused from the background, where pairing still works without it. */
        fun start(context: Context) {
            runCatching {
                context.startForegroundService(Intent(context, DuoScreenAdbPairingService::class.java))
            }.onFailure { DuoLog.w(TAG, "Could not start the pairing service", it) }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, DuoScreenAdbPairingService::class.java)) }
        }
    }
}
