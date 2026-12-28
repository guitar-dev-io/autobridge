package dev.autobridge.legacylink

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.View
import dev.autobridge.R
import dev.autobridge.display.RearDisplays
import dev.autobridge.logging.StructuredLog
import java.lang.ref.WeakReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The LegacyLink session: watches for an external display, puts AutoBridge's window on it, and takes
 * everything down again. See `LEGACYLINK_ARCHITECTURE.md`.
 *
 * With the feature off, [install] registers nothing, so the rest of the app runs as before.
 * Main thread only.
 */
// The application context is the only one held.
@SuppressLint("StaticFieldLeak")
object LegacyLink {
    private const val TAG = "LEGACYLINK"
    private const val CHANNEL_ID = "legacylink"
    private const val NOTIFICATION_ID = 4330

    private val main = Handler(Looper.getMainLooper())
    private var app: Application? = null
    private var listening = false
    /** Displays the user closed LegacyLink on; not reopened until they are unplugged. */
    private val dismissed = mutableSetOf<Int>()
    /** Every window of ours on the legacy display, the last resumed one last. */
    private val windows = mutableListOf<WeakReference<Activity>>()
    private var activeDisplayId: Int? = null

    private val _status = MutableStateFlow<LinkStatus>(LinkStatus.Off)
    val status: StateFlow<LinkStatus> = _status.asStateFlow()

    private val _configs = MutableStateFlow(LegacyLinkConfig())
    val configs: StateFlow<LegacyLinkConfig> = _configs.asStateFlow()
    val config: LegacyLinkConfig get() = _configs.value

    /** Samsung has DeX, which has its own rules for windows and sound on a connected screen. */
    val isSamsung: Boolean = Build.MANUFACTURER.equals("samsung", ignoreCase = true)

    /** The window that input goes to. */
    val topWindow: Activity? get() = windows.asReversed().firstNotNullOfOrNull { it.get()?.takeUnless(Activity::isFinishing) }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            StructuredLog.i(TAG, "display $displayId added")
            refresh()
            val app = app ?: return
            if (config.autoConnect && status.value is LinkStatus.Detected) connect(app)
        }

        override fun onDisplayRemoved(displayId: Int) {
            StructuredLog.i(TAG, "display $displayId removed")
            dismissed -= displayId
            if (displayId == activeDisplayId) closeWindows()
            refresh()
        }

        override fun onDisplayChanged(displayId: Int) = refresh()
    }

    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) {
            if (displayOf(activity) != activeDisplayId) return
            windows.removeAll { it.get() == null || it.get() === activity }
            windows.add(WeakReference(activity))
            if (activity !is LegacyDisplayActivity) applyOverscan(activity)
        }

        override fun onActivityDestroyed(activity: Activity) {
            if (windows.removeAll { it.get() == null || it.get() === activity }) refresh()
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    }

    /** From the Application. */
    fun install(application: Application) {
        app = application
        _configs.value = LegacyLinkSettings.read(application)
        // Debug builds only: the simulator has to be able to switch LegacyLink on.
        SimulatorTransport.start(application)
        applyListening()
    }

    /** Saves [next] and brings the session in line with it. */
    fun update(context: Context, next: LegacyLinkConfig) {
        val before = config
        _configs.value = next
        LegacyLinkSettings.write(context, next)
        if (next.preferredDisplay != before.preferredDisplay) closeWindows()
        applyListening()
        windows.mapNotNull { it.get() }.filterIsInstance<LegacyDisplayActivity>().forEach { it.applyConfig() }
    }

    private fun applyListening() {
        val app = app ?: return
        val manager = app.getSystemService(DisplayManager::class.java) ?: return
        if (config.active && !listening) {
            listening = true
            manager.registerDisplayListener(displayListener, main)
            app.registerActivityLifecycleCallbacks(lifecycle)
        } else if (!config.active && listening) {
            listening = false
            closeWindows()
            dismissed.clear()
            manager.unregisterDisplayListener(displayListener)
            app.unregisterActivityLifecycleCallbacks(lifecycle)
            LegacyInput.reset()
        }
        refresh()
    }

    /** What Android reports about every second screen. */
    fun displays(context: Context): List<RearDisplays.Facts> =
        context.getSystemService(DisplayManager::class.java)?.displays.orEmpty()
            .filter { it.displayId != Display.DEFAULT_DISPLAY }
            .map(RearDisplays::facts)

    fun display(context: Context, id: Int): Display? =
        context.getSystemService(DisplayManager::class.java)?.getDisplay(id)

    fun refresh() {
        val app = app ?: return
        val displays = displays(app)
        val shownOn = activeDisplayId?.takeIf { topWindow != null }
        val next = LegacyLinkRules.status(config.enabled, config.mode, displays, config.preferredDisplay, shownOn)
        if (next != _status.value) {
            StructuredLog.i(TAG, "status $next")
            _status.value = next
        }
        if (next !is LinkStatus.Detected) cancelNotification()
    }

    /**
     * Puts LegacyLink on the display. False when there is no usable display, or Android will not let
     * an app open a window there (the settings screen then offers a [android.app.Presentation]).
     *
     * From the background Android drops the launch without saying so, unless the app may draw over
     * others; a notification is posted then, and one tap on it connects.
     */
    fun connect(context: Context): Boolean {
        if (!config.active) return false
        val target = LegacyLinkRules.select(displays(context), config.preferredDisplay) ?: return false
        if (target.id in dismissed) return false
        val intent = Intent(context, LegacyDisplayActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!canLaunchOn(context, target.id, intent)) {
            StructuredLog.w(TAG, "Android refuses activities on display ${target.id}")
            return false
        }
        activeDisplayId = target.id
        if (!inForeground() && !Settings.canDrawOverlays(context)) {
            postNotification(context)
            return false
        }
        return runCatching {
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(target.id)
            // DeX opens a window in the middle of its desktop; Samsung documents empty bounds as
            // "full screen". The manifest asks the same for the screens opened from the home.
            if (isSamsung) options.setLaunchBounds(Rect())
            context.startActivity(intent, options.toBundle())
        }.onFailure { StructuredLog.w(TAG, "launch on display ${target.id} failed: $it") }.isSuccess
    }

    /** The user's own "connect", which also undoes an earlier "disconnect". */
    fun reconnect(context: Context): Boolean {
        dismissed.clear()
        return connect(context)
    }

    fun disconnect() {
        activeDisplayId?.let { dismissed += it }
        closeWindows()
        refresh()
    }

    fun canLaunchOn(context: Context, displayId: Int, intent: Intent): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS) &&
            context.getSystemService(ActivityManager::class.java)
                ?.isActivityStartAllowedOnDisplay(context, displayId, intent) == true

    /** Called by the window on the legacy display once it knows which display that is. */
    internal fun onWindowShown(activity: LegacyDisplayActivity, displayId: Int) {
        activeDisplayId = displayId
        windows.removeAll { it.get() == null || it.get() === activity }
        windows.add(WeakReference(activity))
        cancelNotification()
        refresh()
    }

    private fun closeWindows() {
        windows.mapNotNull { it.get() }.forEach { it.finish() }
        windows.clear()
        activeDisplayId = null
        LegacyInput.cancel()
        LegacyInput.hideCursor()
    }

    @Suppress("DEPRECATION") // Context.getDisplay() needs API 30; the app supports 29.
    private fun displayOf(activity: Activity): Int = activity.windowManager.defaultDisplay.displayId

    /** AutoBridge's ordinary screens opened on the legacy display get the same overscan margin. */
    private fun applyOverscan(activity: Activity) {
        val content = activity.findViewById<View>(android.R.id.content) ?: return
        val metrics = activity.resources.displayMetrics
        val (x, y) = LegacyViewport.overscanInsets(
            LegacySize(metrics.widthPixels, metrics.heightPixels), config.overscanPercent,
        )
        content.setPadding(x, y, x, y)
    }

    private fun inForeground(): Boolean {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    private fun postNotification(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.legacy_title), NotificationManager.IMPORTANCE_HIGH)
        )
        val open = PendingIntent.getActivity(
            context, 0, LegacyLinkSettingsActivity.intent(context, connect = true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_mirror)
            .setContentTitle(context.getString(R.string.legacy_notification_title))
            .setContentText(context.getString(R.string.legacy_notification_text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    private fun cancelNotification() {
        app?.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }
}
