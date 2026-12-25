package dev.autobridge.display

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import dev.autobridge.input.AutoBridgeAccessibilityService

/**
 * Turns the phone's backlight down to its minimum at once, while the mirrored picture stays bright.
 *
 * A SCREEN_DIM wake lock alone does not dim anything: Android waits for the phone's own screen
 * timeout first, so "dim now" could take ten minutes. An invisible one-pixel window may ask for
 * its own brightness, which takes effect immediately, changes no setting, and goes away with the
 * window. "Display over other apps" allows one, and so does the accessibility service without any
 * further permission; with neither, only the wake lock's slow dimming is left.
 */
internal object PhoneDimOverlay {
    private const val TAG = "AutoBridgeDim"
    private val main = Handler(Looper.getMainLooper())
    private var shown: Pair<WindowManager, View>? = null

    /** [onPhoneTouched] runs when someone touches the phone itself, not the car's screen. */
    fun show(context: Context, onPhoneTouched: () -> Unit) =
        onMain { add(context.applicationContext, onPhoneTouched) }

    /** Whether [show] can do anything: "display over other apps", or the accessibility service. */
    fun isAvailable(context: Context): Boolean =
        Settings.canDrawOverlays(context) || AutoBridgeAccessibilityService.instance != null

    fun hide() = onMain {
        shown?.let { (manager, view) -> runCatching { manager.removeViewImmediate(view) } }
        shown = null
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun add(appContext: Context, onPhoneTouched: () -> Unit) {
        if (shown?.second?.isAttachedToWindow == true) return
        shown = null
        val byPermission = Settings.canDrawOverlays(appContext)
        val owner = if (byPermission) appContext else AutoBridgeAccessibilityService.instance ?: return
        val manager = owner.getSystemService(WindowManager::class.java) ?: return
        val view = View(owner)
        view.setOnTouchListener { _, event ->
            if (isFromPhone(event)) main.post(onPhoneTouched)
            false
        }
        val params = WindowManager.LayoutParams(
            1, 1,
            if (byPermission) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
        }
        runCatching { manager.addView(view, params) }
            .onSuccess { shown = manager to view }
            .onFailure { Log.w(TAG, "Dim window refused", it) }
    }

    /** Touches replayed from the car carry no real input device. */
    private fun isFromPhone(event: MotionEvent): Boolean =
        event.deviceId > 0 && InputDevice.getDevice(event.deviceId)?.isVirtual == false

    private fun onMain(work: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) work() else main.post(work)
    }
}
