package dev.autobridge.radio

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.edit
import dev.autobridge.MainActivity
import dev.autobridge.R
import dev.autobridge.logging.StructuredLog
import dev.autobridge.media.MediaPlaybackClient
import java.util.Calendar

/** The one radio alarm: which station, when, and whether it comes back tomorrow. */
data class RadioAlarmSetting(
    val hour: Int,
    val minute: Int,
    val daily: Boolean,
    val url: String,
    val title: String,
    val logo: String
)

/**
 * Wakes with a station. The system's alarm clock is asked for the exact minute; if the station is
 * not sounding shortly after, the phone's own alarm tone rings instead, so a dead stream or no
 * network never means oversleeping.
 */
object RadioAlarm {
    private const val PREFS = "autobridge_radio_alarm"
    private const val ACTION_FIRE = "dev.autobridge.action.RADIO_ALARM"
    private const val TAG = "RadioAlarm"
    private const val CHANNEL = "radio_alarm"
    private const val NOTIFICATION_ID = 4711

    /** A broadcast may stay open about 10 s, so the check comes just inside that. */
    private const val CHECK_AFTER_MS = 8_500L

    fun get(context: Context): RadioAlarmSetting? {
        val p = prefs(context)
        val url = p.getString("url", null) ?: return null
        return RadioAlarmSetting(
            p.getInt("hour", 7), p.getInt("minute", 0), p.getBoolean("daily", false),
            url, p.getString("title", "").orEmpty(), p.getString("logo", "").orEmpty()
        )
    }

    /** Whether the system lets the app ring at an exact minute; on Android 14 the user grants it. */
    fun allowed(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    /** Saves and arms; false, and nothing saved, when exact alarms are not allowed. */
    fun set(context: Context, alarm: RadioAlarmSetting): Boolean {
        if (!allowed(context)) return false
        prefs(context).edit {
            putInt("hour", alarm.hour)
            putInt("minute", alarm.minute)
            putBoolean("daily", alarm.daily)
            putString("url", alarm.url)
            putString("title", alarm.title)
            putString("logo", alarm.logo)
        }
        arm(context)
        return true
    }

    fun cancel(context: Context) {
        context.getSystemService(AlarmManager::class.java).cancel(fireIntent(context))
        prefs(context).edit { clear() }
    }

    /** The next time the clock reads [hour]:[minute] after [now], in [zone]'s calendar. */
    fun nextTrigger(now: Long, hour: Int, minute: Int, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): Long {
        val at = Calendar.getInstance(zone).apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (at.timeInMillis <= now) at.add(Calendar.DAY_OF_MONTH, 1)
        return at.timeInMillis
    }

    private fun arm(context: Context) {
        val alarm = get(context) ?: return
        if (!allowed(context)) return
        val show = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val at = nextTrigger(System.currentTimeMillis(), alarm.hour, alarm.minute)
        context.getSystemService(AlarmManager::class.java)
            .setAlarmClock(AlarmManager.AlarmClockInfo(at, show), fireIntent(context))
        StructuredLog.i(TAG, "armed for %02d:%02d daily=%s".format(alarm.hour, alarm.minute, alarm.daily))
    }

    private fun fireIntent(context: Context) = PendingIntent.getBroadcast(
        context, 0, Intent(context, Receiver::class.java).setAction(ACTION_FIRE),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun fire(context: Context, done: () -> Unit) {
        val alarm = get(context) ?: return done()
        if (alarm.daily) arm(context) else prefs(context).edit { clear() }

        // A muted media stream would make a silent alarm.
        val audio = context.getSystemService(AudioManager::class.java)
        val least = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 3
        if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) < least) {
            runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, least, 0) }
        }

        val station = RadioStation(
            RadioSourceType.INTERNET_RADIO, id = alarm.url, title = alarm.title, streamUrl = alarm.url, logo = alarm.logo
        )
        RadioRepository.RadioHistory.recordPlayback(context, station)
        val client = MediaPlaybackClient(context)
        client.connect(
            onConnected = { client.playPlaylist(listOf(alarm.url), 0, listOf(alarm.title), listOf(alarm.logo)) },
            onError = { StructuredLog.w(TAG, "no media session") }
        )
        Handler(Looper.getMainLooper()).postDelayed({
            if (!client.isPlaying) ringInstead(context, alarm.title)
            client.disconnect()
            done()
        }, CHECK_AFTER_MS)
    }

    private fun ringInstead(context: Context, station: String) {
        StructuredLog.w(TAG, "station not playing; ringing the alarm tone")
        val tone = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.radio_alarm), NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(tone, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
                enableVibration(true)
            }
        )
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_radio_timer)
            .setContentTitle(context.getString(R.string.radio_alarm))
            .setContentText(context.getString(R.string.radio_alarm_failed, station))
            .setCategory(Notification.CATEGORY_ALARM)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        // Keeps sounding until the notification is opened or swiped away.
        notification.flags = notification.flags or Notification.FLAG_INSISTENT
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Rings on time, and arms again after a restart, an update or a change of clock. */
    class Receiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val app = context.applicationContext
            if (intent.action != ACTION_FIRE) return arm(app)
            val pending = goAsync()
            fire(app) { pending.finish() }
        }
    }
}
