package dev.autobridge.livemap

import android.app.Activity
import android.app.Application
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import dev.autobridge.logging.StructuredLog
import java.lang.ref.WeakReference

/**
 * Feeds [LiveMapLoopGuard]: watches which AutoBridge screen fills the phone while a capture runs and
 * ends a capture that is filming it. The check waits [SETTLE_MS], because Android can be seconds late
 * in saying that the map is now hidden behind AutoBridge, and until then the two look the same.
 * Ending a good capture costs the user a new consent; a few seconds of a real loop costs little.
 */
internal class LiveMapGuard(private val app: Application, private val onLoop: () -> Unit) :
    Application.ActivityLifecycleCallbacks {
    private val handler = Handler(Looper.getMainLooper())
    private val check = Runnable { check() }
    private var front: WeakReference<Activity>? = null

    fun start() = app.registerActivityLifecycleCallbacks(this)

    fun stop() {
        handler.removeCallbacks(check)
        app.unregisterActivityLifecycleCallbacks(this)
        front = null
    }

    /** Something about the captured content changed. */
    fun onContentChanged() = schedule()

    private fun schedule() {
        handler.removeCallbacks(check)
        handler.postDelayed(check, SETTLE_MS)
    }

    private fun check() {
        val activity = front?.get() ?: return
        val display = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY) ?: return
        val mode = display.mode
        val turned = display.rotation % 2 == 1
        val status = LiveMapSession.status.value
        val loops = LiveMapLoopGuard.filmsItself(
            ownFullscreenInFront = !activity.isInMultiWindowMode && !activity.isInPictureInPictureMode,
            contentVisible = status.state == LiveMapState.CAPTURING,
            picturesArriving = LiveMapSession.quietMs < ARRIVING_MS,
            contentWidth = status.contentWidth,
            contentHeight = status.contentHeight,
            screenWidth = if (turned) mode.physicalHeight else mode.physicalWidth,
            screenHeight = if (turned) mode.physicalWidth else mode.physicalHeight
        )
        if (!loops) {
            // The pictures may only be resting: look again while the rest still fits.
            if (status.state == LiveMapState.CAPTURING) schedule()
            return
        }
        StructuredLog.w("LiveMap", "the capture shows AutoBridge itself; stopping it")
        onLoop()
    }

    override fun onActivityResumed(activity: Activity) {
        // A pane's activity runs on its own display and is not what the phone shows.
        @Suppress("DEPRECATION")
        val displayId = activity.windowManager.defaultDisplay?.displayId
        if (displayId != Display.DEFAULT_DISPLAY) return
        front = WeakReference(activity)
        schedule()
    }

    override fun onActivityPaused(activity: Activity) {
        if (front?.get() === activity) front = null
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    private companion object {
        const val SETTLE_MS = 6_000L
        const val ARRIVING_MS = 2_000L
    }
}
