package dev.autobridge.rear.wifi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import dev.autobridge.R
import dev.autobridge.logging.StructuredLog
import java.util.concurrent.Executors

/**
 * Sends to the paired rear-screen tablet, and keeps the phone's notification for it.
 *
 * The tablet's address is the last one seen; when that no longer answers (a new hotspot address,
 * a tablet restarted) the tablet is looked up again on the Wi-Fi by its id for a few seconds, and
 * the send is retried once at the new address.
 */
object RearSender {
    private const val TAG = "REAR_WIFI_TX"
    private const val CHANNEL_ID = "rear_screen"
    private const val NOTIFICATION_ID = 4319
    private const val LOOKUP_MS = 5_000L
    const val ACTION_TOGGLE = "dev.autobridge.rear.wifi.TOGGLE"
    const val ACTION_MUTE = "dev.autobridge.rear.wifi.MUTE"
    const val ACTION_STOP = "dev.autobridge.rear.wifi.STOP"

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    /** How a send ended, so the phone can say what to do about a failure. */
    enum class Outcome { SENT, NOT_PAIRED, UNREACHABLE, FAILED }

    /** A reply that refused with 401 means the tablet no longer knows this phone. */
    internal fun outcomeOf(reply: RearClient.Reply?): Outcome = when {
        reply == null -> Outcome.UNREACHABLE
        reply.ok -> Outcome.SENT
        reply.code == 401 -> Outcome.NOT_PAIRED
        else -> Outcome.FAILED
    }

    /**
     * Whether the tablet can open [url] itself: it fetches the video on its own, so a file on the
     * phone (content://, file://) or an address that only means the phone (localhost) won't play.
     */
    fun canReach(url: String): Boolean {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase() !in setOf("http", "https")) return false
        val host = uri.host?.lowercase() ?: return false
        return host != "localhost" && !host.startsWith("127.") && host != "::1" && host != "[::1]"
    }

    /** Whether there is a paired tablet to send to. */
    fun hasTablet(context: Context): Boolean = RearTablets.active(context) != null

    /** Plays [command] on the paired tablet; [done] says how it went. Main thread. */
    fun send(context: Context, command: RearProtocol.Play, done: (Outcome) -> Unit) {
        val app = context.applicationContext
        val tablet = RearTablets.active(app) ?: return done(Outcome.NOT_PAIRED)
        io.execute {
            when (val outcome = outcomeOf(RearClient.play(tablet, command))) {
                Outcome.SENT -> main.post { finished(app, tablet, command, done) }
                Outcome.UNREACHABLE -> main.post { lookUpAndRetry(app, tablet, command, done) }
                else -> {
                    // It answered but refused, e.g. it forgot this phone ("Unpair all").
                    StructuredLog.w(TAG, "tablet refused play: $outcome")
                    main.post { done(outcome) }
                }
            }
        }
    }

    private fun lookUpAndRetry(app: Context, tablet: RearTablets.Tablet, command: RearProtocol.Play, done: (Outcome) -> Unit) {
        var settled = false
        lateinit var finder: RearFinder
        val giveUp = Runnable {
            if (settled) return@Runnable
            settled = true
            finder.stop()
            StructuredLog.w(TAG, "tablet ${tablet.name} not found on the Wi-Fi")
            done(Outcome.UNREACHABLE)
        }
        finder = RearFinder(app) { found ->
            if (settled || found.info.id != tablet.id) return@RearFinder
            settled = true
            finder.stop()
            main.removeCallbacks(giveUp)
            RearTablets.moved(app, tablet.id, found.host, found.port)
            val moved = tablet.copy(host = found.host, port = found.port)
            io.execute {
                val outcome = outcomeOf(RearClient.play(moved, command))
                main.post { if (outcome == Outcome.SENT) finished(app, moved, command, done) else done(outcome) }
            }
        }
        finder.start()
        main.postDelayed(giveUp, LOOKUP_MS)
    }

    private fun finished(app: Context, tablet: RearTablets.Tablet, command: RearProtocol.Play, done: (Outcome) -> Unit) {
        StructuredLog.i(TAG, "sent to ${tablet.name} muted=${command.muted}")
        notify(app, tablet, RearProtocol.Status(playing = true, muted = command.muted, title = command.title))
        done(Outcome.SENT)
    }

    /** What a control button's answer means for the phone. */
    internal enum class AfterControl { SHOW, CLEAR, LOST, NOT_PAIRED }

    /**
     * Reads the answer to a control button. [status] is the tablet's state afterwards; a stop does
     * not ask for it. Only an answer from the tablet clears the controls: when none came the video
     * may well still be playing, and the controls are the way to stop it.
     */
    internal fun afterControl(stop: Boolean, reply: RearClient.Reply?, status: RearProtocol.Status?): AfterControl = when {
        reply == null -> AfterControl.LOST
        reply.code == 401 -> AfterControl.NOT_PAIRED
        !reply.ok -> AfterControl.LOST
        stop -> AfterControl.CLEAR
        status == null -> AfterControl.LOST
        isIdle(status) -> AfterControl.CLEAR
        else -> AfterControl.SHOW
    }

    /** The tablet is on its pairing screen, with no video. */
    internal fun isIdle(status: RearProtocol.Status): Boolean = !status.playing && status.title.isBlank()

    /** What was last sent and not stopped since, as far as the phone knows. Main thread only. */
    private var showing: RearProtocol.Status? = null

    /**
     * What the tablet is playing for this phone, asked afresh because the tablet's own Back button
     * may have ended it; null when nothing is or it does not answer. Main thread.
     */
    fun nowShowing(context: Context, done: (RearProtocol.Status?) -> Unit) {
        val app = context.applicationContext
        val tablet = RearTablets.active(app)
        if (tablet == null || showing == null) return done(null)
        io.execute {
            val status = RearClient.status(tablet)
            main.post {
                if (status != null && isIdle(status)) cancel(app)
                done(status?.takeUnless(::isIdle))
            }
        }
    }

    /**
     * Runs a control button (the notification's, or the player's) against the tablet, then redraws
     * the notification from its answer. A tablet that does not answer is said so, and keeps its
     * notification so the button can be pressed again.
     */
    fun control(context: Context, action: String) {
        val app = context.applicationContext
        val tablet = RearTablets.active(app) ?: return
        val path = when (action) {
            ACTION_TOGGLE -> "/toggle"
            ACTION_MUTE -> "/mute"
            ACTION_STOP -> "/stop"
            else -> return
        }
        io.execute {
            val stop = action == ACTION_STOP
            val reply = RearClient.command(tablet, path)
            val status = if (stop || reply?.ok != true) null else {
                // Give the tablet's player a moment to change state before asking.
                Thread.sleep(300)
                RearClient.status(tablet)
            }
            main.post {
                when (afterControl(stop, reply, status)) {
                    AfterControl.SHOW -> status?.let { notify(app, tablet, it) }
                    AfterControl.CLEAR -> cancel(app)
                    AfterControl.LOST -> {
                        StructuredLog.w(TAG, "no answer to $path from ${tablet.name}")
                        showing?.let { notify(app, tablet, it, lost = true) }
                        say(app, R.string.player_send_rear_unreachable)
                    }
                    AfterControl.NOT_PAIRED -> {
                        cancel(app)
                        say(app, R.string.player_send_rear_not_paired)
                    }
                }
            }
        }
    }

    private fun say(app: Context, message: Int) =
        android.widget.Toast.makeText(app, message, android.widget.Toast.LENGTH_LONG).show()

    fun cancel(context: Context) {
        showing = null
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    /** [lost]: the tablet did not answer; the notification says so and can be swiped away. */
    private fun notify(app: Context, tablet: RearTablets.Tablet, status: RearProtocol.Status, lost: Boolean = false) {
        showing = status
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, app.getString(R.string.rear_notification_channel), NotificationManager.IMPORTANCE_LOW)
        )
        fun button(label: Int, action: String, code: Int) = Notification.Action.Builder(
            null, app.getString(label),
            PendingIntent.getBroadcast(
                app, code, Intent(app, ControlReceiver::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        ).build()
        val text = if (lost) app.getString(R.string.player_send_rear_unreachable)
            else if (status.muted) app.getString(R.string.rear_notification_muted, status.title) else status.title
        val notification = Notification.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_tv)
            .setContentTitle(app.getString(R.string.rear_wifi_notification_title, tablet.name))
            .setContentText(text)
            .addAction(button(if (status.playing) R.string.rear_notification_pause else R.string.rear_notification_play, ACTION_TOGGLE, 11))
            .addAction(button(if (status.muted) R.string.rear_notification_unmute else R.string.rear_notification_mute, ACTION_MUTE, 12))
            .addAction(button(R.string.rear_notification_stop, ACTION_STOP, 13))
            .setOngoing(!lost)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    /** The notification's buttons; declared in the manifest, not exported. */
    class ControlReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            control(context, intent.action ?: return)
        }
    }
}
