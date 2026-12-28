package dev.autobridge.navigation

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import dev.autobridge.logging.StructuredLog
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Feeds [Navigation] from the navigation app's ongoing notification. Needs only the Notification
 * access the user grants in Android's settings.
 *
 * Android delivers every app's notifications here; anything that is not a supported navigation app
 * is dropped on its package name, before a word of it is read. Nothing is stored or sent anywhere,
 * and no guidance text is logged.
 */
class NavigationListenerService : NotificationListenerService() {
    private val handler = Handler(Looper.getMainLooper())
    private val tick = Runnable {
        Navigation.tracker.tick(SystemClock.elapsedRealtime())
        schedule()
    }
    private var scope = MainScope()
    private var connected = false

    override fun onListenerConnected() {
        connected = true
        Navigation.tracker.onAccess(true, NavigationAccess.providerInstalled(this), now())
        Navigation.tracker.onConnected(now())
        scope = MainScope()
        // Turning the widget on (or back on) picks up a trip that is already running; off drops it.
        scope.launch {
            NavSettings.config.collect { config ->
                if (!connected) return@collect
                if (config.enabled) readActive() else Navigation.tracker.reset(now())
                schedule()
            }
        }
    }

    override fun onListenerDisconnected() {
        connected = false
        scope.cancel()
        handler.removeCallbacks(tick)
        Navigation.tracker.onDisconnected(now())
        if (NavigationAccess.granted(this)) {
            runCatching { requestRebind(ComponentName(this, NavigationListenerService::class.java)) }
        } else {
            Navigation.tracker.onAccess(false, NavigationAccess.providerInstalled(this), now())
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || !NavSettings.current().enabled) return
        handle(sbn)
        schedule()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null || NavProviders.forPackage(sbn.packageName) == null) return
        Navigation.tracker.onRemoved(sbn.key, now())
        schedule()
    }

    private fun readActive() {
        runCatching { activeNotifications?.forEach(::handle) }
            .onFailure { StructuredLog.w(TAG, "active notifications unavailable: ${it.javaClass.simpleName}") }
    }

    private fun handle(sbn: StatusBarNotification) {
        val provider = NavProviders.forPackage(sbn.packageName) ?: return
        if (provider.id != NavSettings.current().provider || !sbn.isOngoing) return
        runCatching {
            var notification = NotificationReader.read(this, sbn)
            var info = provider.parse(notification)
            // Some Maps versions draw the trip in a custom layout and leave the extras thin.
            if (info?.nextDistance == null && info?.rerouting != true) {
                val drawn = NotificationReader.layoutTexts(this, sbn.notification)
                if (drawn.isNotEmpty()) {
                    notification = notification.copy(texts = notification.texts + drawn)
                    info = provider.parse(notification)
                }
            }
            if (provider.isNavigation(notification)) Navigation.tracker.onNotification(sbn.key, info, now())
        }.onFailure { StructuredLog.w(TAG, "notification not read: ${it.javaClass.simpleName}") }
    }

    private fun schedule() {
        handler.removeCallbacks(tick)
        val due = Navigation.tracker.nextDeadlineMs() ?: return
        handler.postDelayed(tick, (due - now()).coerceAtLeast(0) + 50)
    }

    private fun now() = SystemClock.elapsedRealtime()

    private companion object {
        const val TAG = "NavListener"
    }
}

/** Turns an Android notification into the plain [NavNotification] the providers read. */
internal object NotificationReader {
    private val TEXT_KEYS = listOf(
        Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, "android.shortCriticalText",
        Notification.EXTRA_SUB_TEXT, Notification.EXTRA_BIG_TEXT, Notification.EXTRA_TITLE_BIG,
        Notification.EXTRA_INFO_TEXT, Notification.EXTRA_SUMMARY_TEXT
    )
    private const val ICON_PX = 192

    fun read(context: Context, sbn: StatusBarNotification): NavNotification {
        val n = sbn.notification
        return NavNotification(
            packageName = sbn.packageName,
            ongoing = sbn.isOngoing,
            category = n.category,
            texts = TEXT_KEYS.mapNotNull { n.extras.getCharSequence(it)?.toString() },
            icon = icon(context, n)
        )
    }

    /** The text of the notification's own layout, when it has one. */
    fun layoutTexts(context: Context, n: Notification): List<String> = runCatching {
        @Suppress("DEPRECATION")
        val views = n.bigContentView ?: n.contentView ?: return emptyList()
        val out = mutableListOf<String>()
        fun walk(view: View) {
            if (view is TextView && view.visibility == View.VISIBLE) view.text?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)
            if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
        }
        walk(views.apply(context.applicationContext, FrameLayout(context)))
        out
    }.getOrDefault(emptyList())

    /**
     * The large icon, which in a navigation notification is the maneuver arrow. Only a shape on a
     * transparent ground is kept, since the widget tints it with the theme's colour.
     */
    private fun icon(context: Context, n: Notification): NavIcon? = runCatching {
        val drawable = n.getLargeIcon()?.loadDrawable(context) ?: return null
        val bitmap = Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, ICON_PX, ICON_PX)
        drawable.draw(Canvas(bitmap))
        val pixels = IntArray(ICON_PX * ICON_PX).also { bitmap.getPixels(it, 0, ICON_PX, 0, 0, ICON_PX, ICON_PX) }
        var covered = 0
        var hash = 1125899906842597L
        for (i in pixels.indices) {
            val alpha = pixels[i] ushr 24
            if (alpha > 127) covered++
            if (i % 7 == 0) hash = 31 * hash + (alpha shr 5)
        }
        val share = covered.toFloat() / pixels.size
        if (share < 0.02f || share > 0.75f) null else NavIcon(hash, bitmap)
    }.getOrNull()
}

/** The Notification access grant and whether there is a navigation app to listen to. */
object NavigationAccess {
    fun granted(context: Context): Boolean =
        androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

    fun providerInstalled(context: Context): Boolean = NavSettings.current().provider.let { id ->
        NavProviders.ALL.first { it.id == id }.packageNames.any { name ->
            try {
                context.packageManager.getApplicationInfo(name, 0).enabled
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
        }
    }

    /** Re-checks both; screens call it as they come to the front, since neither sends an event. */
    fun refresh(context: Context) =
        Navigation.tracker.onAccess(granted(context), providerInstalled(context), SystemClock.elapsedRealtime())
}
