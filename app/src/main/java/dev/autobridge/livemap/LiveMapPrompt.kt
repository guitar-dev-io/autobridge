package dev.autobridge.livemap

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.autobridge.R
import dev.autobridge.logging.StructuredLog

/**
 * A notification on the phone for the two things only the phone can do: give the capture consent,
 * and bring Google Maps to the front. A car app may not start a phone activity itself, so the car's
 * button posts this and the user taps it.
 */
internal object LiveMapPrompt {
    private const val CHANNEL = "autobridge_live_map_prompt"
    private const val NOTIFICATION_ID = 2112
    private const val TIMEOUT_MS = 2 * 60_000L

    fun askToStart(context: Context): Boolean =
        post(context, R.string.live_map_prompt_start_title, R.string.live_map_prompt_start_text, LiveMapActivity.intent(context, ask = true))

    fun askToOpenMaps(context: Context): Boolean {
        val maps = context.packageManager.getLaunchIntentForPackage(LiveMapFeature.MAPS_PACKAGE) ?: return false
        return post(context, R.string.live_map_prompt_maps_title, R.string.live_map_prompt_maps_text, maps)
    }

    fun cancel(context: Context) = NotificationManagerCompat.from(context.applicationContext).cancel(NOTIFICATION_ID)

    /** False when the phone does not show AutoBridge's notifications. */
    private fun post(context: Context, title: Int, text: Int, target: Intent): Boolean {
        val app = context.applicationContext
        val manager = NotificationManagerCompat.from(app)
        if (!manager.areNotificationsEnabled()) return false
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, app.getString(R.string.live_map_prompt_channel), NotificationManager.IMPORTANCE_HIGH)
        )
        if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val open = PendingIntent.getActivity(
            app, title, target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_menu_map)
            .setContentTitle(context.getString(title))
            .setContentText(context.getString(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setTimeoutAfter(TIMEOUT_MS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        return try {
            manager.notify(NOTIFICATION_ID, notification)
            true
        } catch (e: SecurityException) {
            StructuredLog.w("LiveMap", "prompt not allowed: $e")
            false
        }
    }
}

/** Runs a control tapped on the car, and says what happened in the words for the car's toast. */
internal object LiveMapCarActions {
    fun run(context: Context, action: LiveMapAction): Int? = when (action) {
        LiveMapAction.START ->
            if (LiveMapPrompt.askToStart(context)) R.string.live_map_toast_check_phone else R.string.live_map_toast_open_app
        LiveMapAction.OPEN_MAPS -> when {
            !LiveMapFeature.isMapsInstalled(context) -> R.string.live_map_maps_missing
            LiveMapPrompt.askToOpenMaps(context) -> R.string.live_map_toast_check_phone
            else -> R.string.live_map_toast_open_app
        }
        LiveMapAction.STOP -> {
            LiveMapService.stop(context)
            null
        }
        else -> null
    }
}
