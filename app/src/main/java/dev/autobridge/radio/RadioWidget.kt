package dev.autobridge.radio

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import android.widget.RemoteViews
import dev.autobridge.MainActivity
import dev.autobridge.R
import dev.autobridge.media.ResumeMediaButtonReceiver

/**
 * The home-screen widget: the last station and one button. The button is the same media button a
 * headset sends, so it brings the station back when nothing is loaded and pauses it when it is.
 */
class RadioWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = update(context)

    companion object {
        /** Redraws every placed widget; cheap when there is none. */
        fun update(context: Context, playing: Boolean = false) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(context, RadioWidget::class.java))
            if (ids.isEmpty()) return
            val station = RadioQueue.lastPlayed(context)?.let { it.stations[it.startIndex] }
            val views = RemoteViews(context.packageName, R.layout.widget_radio)
            val open = PendingIntent.getActivity(
                context, 0, Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            views.setTextViewText(R.id.widget_radio_title, station?.title ?: context.getString(R.string.radio_widget_empty))
            views.setOnClickPendingIntent(R.id.widget_radio_root, open)
            views.setImageViewResource(R.id.widget_radio_play, if (playing) R.drawable.ic_radio_pause else R.drawable.ic_radio_play)
            views.setContentDescription(
                R.id.widget_radio_play, context.getString(if (playing) R.string.player_pause else R.string.player_play)
            )
            // With no station yet there is nothing to play, so the button opens the app.
            views.setOnClickPendingIntent(R.id.widget_radio_play, if (station == null) open else playPause(context))
            manager.updateAppWidget(ids, views)
        }

        private fun playPause(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context, 1,
            Intent(Intent.ACTION_MEDIA_BUTTON)
                .setClass(context, ResumeMediaButtonReceiver::class.java)
                .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }
}
