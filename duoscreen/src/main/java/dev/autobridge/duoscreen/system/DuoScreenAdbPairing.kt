package dev.autobridge.duoscreen.system

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import dev.autobridge.duoscreen.DuoLog
import dev.autobridge.duoscreen.DuoScreenHost
import dev.autobridge.duoscreen.R
import io.github.muntashirakon.adb.android.AdbMdns
import kotlin.concurrent.thread

/**
 * Pairing AutoBridge with this phone's Wireless debugging, on the phone itself.
 *
 * The "Pair device with pairing code" dialog in Settings closes as soon as another app comes to
 * the front, so the code is typed into a notification instead (its reply box opens over the
 * dialog without closing it). Meanwhile the dialog's port is found on the network (mDNS
 * `_adb-tls-pairing._tcp`), so the driver only types the six digits.
 */
object DuoScreenAdbPairing {
    private const val TAG = "AutoBridgeDuoAdbPair"
    private const val CHANNEL_ID = "duo_adb_pairing"
    internal const val NOTIFICATION_ID = 4331
    internal const val KEY_CODE = "code"
    internal const val ACTION_PAIR = "dev.autobridge.duoscreen.ADB_PAIR"

    /** How long a typed code waits for the open dialog to be found; inside a broadcast's time. */
    private const val FIND_DIALOG_MS = 7_000L

    @Volatile private var endpoints = AdbPairingEndpoints()

    /** The notification as last shown, which [DuoScreenAdbPairingService] runs under. */
    @Volatile internal var current: Notification? = null
        private set
    private var discovery: AdbMdns? = null

    /** What to do once paired, instead of starting Duo Screen's helper; see [begin]. */
    @Volatile private var onPaired: ((Context) -> Unit)? = null

    /**
     * Starts looking for the pairing dialog, posts the notification to type the code in, and
     * opens Developer options so the driver can go to Wireless debugging › Pair device with
     * pairing code.
     *
     * [onPaired] runs on a worker thread after a successful pairing; without one, Duo Screen's
     * helper is started.
     */
    fun begin(context: Context, onPaired: ((Context) -> Unit)? = null) {
        val app = context.applicationContext
        this.onPaired = onPaired
        restartDiscovery(app)
        notify(app, app.getString(R.string.duo_screen_adb_pair_text), withReply = true)
        DuoScreenAdbPairingService.start(app)
        runCatching {
            app.startActivity(
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    fun cancel(context: Context) {
        stopDiscovery()
        onPaired = null
        DuoScreenAdbPairingService.stop(context)
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
    }

    /**
     * Looks for pairing dialogs afresh. Each opening of the dialog listens on a new port, so what an
     * earlier search found is dropped rather than trusted.
     */
    @Synchronized
    private fun restartDiscovery(context: Context) {
        stopDiscovery()
        val found = AdbPairingEndpoints()
        endpoints = found
        discovery = AdbMdns(context, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { host, port ->
            if (host != null && port > 0) {
                found.add(host.hostAddress, port)
                DuoLog.i(TAG, "Pairing dialog found on port $port")
            }
        }.also { it.start() }
    }

    @Synchronized
    private fun stopDiscovery() {
        runCatching { discovery?.stop() }
        discovery = null
    }

    /**
     * The code typed into the notification; pairs on a worker thread and reports back.
     *
     * The dialog is searched for again at this point. HyperOS freezes an app soon after it leaves
     * the screen, so a dialog closed and opened again meanwhile went unnoticed, and the code would
     * go to the old one's port.
     */
    internal fun onCode(context: Context, code: String, done: () -> Unit) {
        val app = context.applicationContext
        notify(app, app.getString(R.string.duo_screen_adb_pair_working), withReply = false)
        // Holds the process through pairing and what follows, also when it was restarted meanwhile.
        DuoScreenAdbPairingService.start(app)
        thread(name = "DuoAdbPair", isDaemon = true) {
            restartDiscovery(app)
            val result = pairWithOpenDialog(app, code)
            // The broadcast is done here; what follows can take longer than it may run.
            done()
            if (result != DuoScreenAdbOps.PairResult.PAIRED) {
                val text = if (result == DuoScreenAdbOps.PairResult.REJECTED) {
                    app.getString(R.string.duo_screen_adb_pair_failed, DuoScreenAdbOps.lastError.orEmpty())
                } else {
                    app.getString(R.string.duo_screen_adb_pair_no_dialog)
                }
                notify(app, text, withReply = true)
                return@thread
            }
            stopDiscovery()
            notify(app, app.getString(R.string.duo_screen_adb_pair_ok), withReply = false)
            DuoLog.i(TAG, "Paired; connecting")
            val next = onPaired
            if (next != null) {
                next(app)
                // Unless that asked for pairing again, which put up a new notification.
                if (onPaired === next) cancel(app)
                return@thread
            }
            val started = DuoScreenAdbOps.start(app)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (started == DuoScreenAdbOps.Result.READY) {
                    DuoScreenHost.onBackendReady()
                    cancel(app)
                } else {
                    notify(
                        app,
                        app.getString(R.string.duo_screen_adb_failed, DuoScreenAdbOps.lastError.orEmpty()),
                        withReply = false,
                    )
                    DuoScreenAdbPairingService.stop(app)
                }
            }
        }
    }

    /** Tries every dialog found within [FIND_DIALOG_MS], newest first, until one answers. */
    private fun pairWithOpenDialog(app: Context, code: String): DuoScreenAdbOps.PairResult {
        val deadline = android.os.SystemClock.elapsedRealtime() + FIND_DIALOG_MS
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val endpoint = endpoints.takeNewest()
            if (endpoint == null) {
                Thread.sleep(100)
                continue
            }
            // Loopback works on most phones and is tried first, then the address it announced.
            for (host in listOfNotNull("127.0.0.1", endpoint.host).distinct()) {
                val result = DuoScreenAdbOps.pair(app, host, endpoint.port, code)
                if (result != DuoScreenAdbOps.PairResult.UNREACHABLE) return result
            }
        }
        return DuoScreenAdbOps.PairResult.UNREACHABLE
    }

    private fun notify(context: Context, text: String, withReply: Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.duo_screen_adb_pair_channel),
                NotificationManager.IMPORTANCE_HIGH,
            )
        )
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle(context.getString(R.string.duo_screen_adb_pair_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            // Its own group: Android otherwise bundles it with AutoBridge's other notifications, and
            // a bundled one hides the "Enter code" button.
            .setGroup(CHANNEL_ID)
        if (withReply) {
            val reply = PendingIntent.getBroadcast(
                context, 0,
                Intent(context, DuoScreenAdbPairReceiver::class.java).setAction(ACTION_PAIR),
                // RemoteInput needs the system to write the typed code into the intent.
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            val input = RemoteInput.Builder(KEY_CODE)
                .setLabel(context.getString(R.string.duo_screen_adb_pair_hint))
                .build()
            builder.addAction(
                Notification.Action.Builder(null, context.getString(R.string.duo_screen_adb_pair_action), reply)
                    .addRemoteInput(input)
                    .build()
            )
        }
        val notification = builder.build()
        current = notification
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
            .onFailure { DuoLog.w(TAG, "Could not post the pairing notification", it) }
    }
}

/** Receives the pairing code typed into [DuoScreenAdbPairing]'s notification. */
class DuoScreenAdbPairReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != DuoScreenAdbPairing.ACTION_PAIR) return
        val code = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(DuoScreenAdbPairing.KEY_CODE)
            ?.toString()
            ?.filter { it.isDigit() }
            .orEmpty()
        if (code.isEmpty()) return
        val pending = goAsync()
        DuoScreenAdbPairing.onCode(context, code) { pending.finish() }
    }
}
