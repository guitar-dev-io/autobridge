package dev.autobridge.legacylink

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.i18n.AppLocale

/**
 * The phone's half of the HID input bridge, and the calibration screen. **Experimental.**
 *
 * Android gives a touch screen or mouse that is not tied to a port to the phone's own display, and
 * an app has no public way to move it to another one. So while this screen is in front, the events
 * of *external* devices are taken here and dispatched into AutoBridge's window on the legacy display
 * ([LegacyInput.forward]). The phone's own touch screen keeps working this screen as usual.
 *
 * Its limits are Android's: the phone screen has to stay on and unlocked with this in front, Home
 * and the system gestures stay with the phone, and only AutoBridge's own screens can be driven.
 */
class LegacyInputActivity : Activity() {

    companion object {
        private const val EXTRA_CALIBRATE = "calibrate"

        fun intent(context: Context, calibrate: Boolean = false): Intent =
            Intent(context, LegacyInputActivity::class.java).putExtra(EXTRA_CALIBRATE, calibrate)
    }

    private val samples = mutableListOf<Pair<Float, Float>>()
    private var target: TargetDrawable? = null
    private var targetHost: View? = null
    private lateinit var message: TextView

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.rebase(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // The screen has to stay on, not be bright.
        window.attributes = window.attributes.apply { screenBrightness = 0.05f }
        message = TextView(this).apply {
            setTextColor(Color.LTGRAY)
            setBackgroundColor(Color.BLACK)
            gravity = Gravity.CENTER
            textSize = 16f
            setPadding(48, 48, 48, 48)
            setText(R.string.legacy_input_message)
        }
        setContentView(message)
    }

    override fun onResume() {
        super.onResume()
        if (intent.getBooleanExtra(EXTRA_CALIBRATE, false)) startCalibration()
    }

    override fun onPause() {
        endCalibration()
        LegacyInput.cancel()
        super.onPause()
    }

    private fun startCalibration() {
        val view = LegacyLink.topWindow?.window?.decorView
        if (view == null || view.width == 0) {
            Toast.makeText(this, R.string.legacy_calibrate_no_display, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        samples.clear()
        targetHost = view
        target = TargetDrawable().also { view.overlay.add(it) }
        LegacyInput.calibrationSink = ::sample
        showTarget()
    }

    private fun showTarget() {
        val view = targetHost ?: return
        val (x, y) = TouchCalibration.TARGETS[samples.size]
        target?.setBounds(0, 0, view.width, view.height)
        target?.move(x * view.width, y * view.height)
        val step: Int = samples.size + 1
        val steps: Int = TouchCalibration.TARGETS.size
        message.text = getString(R.string.legacy_calibrate_step, step, steps)
    }

    private fun sample(x: Float, y: Float) {
        samples += x to y
        if (samples.size < TouchCalibration.TARGETS.size) return showTarget()
        val solved = TouchCalibration.solve(samples)
        if (solved != null) LegacyLink.update(this, LegacyLink.config.copy(calibration = solved))
        Toast.makeText(
            this,
            if (solved != null) R.string.legacy_calibrate_done else R.string.legacy_calibrate_failed,
            Toast.LENGTH_LONG,
        ).show()
        // Not from inside the event being dispatched.
        window.decorView.post { finish() }
    }

    private fun endCalibration() {
        LegacyInput.calibrationSink = null
        target?.let { targetHost?.overlay?.remove(it) }
        target = null
        targetHost = null
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        bridge(event) || super.dispatchTouchEvent(event)

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        bridge(event) || super.dispatchGenericMotionEvent(event)

    private fun bridge(event: MotionEvent): Boolean {
        if (!LegacyInput.isExternal(event)) return false
        val size = screenSize()
        return LegacyInput.forward(event, size.first, size.second)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val external = event.device?.isExternal == true
        val volume = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        if (external && !volume && LegacyInput.key(event.keyCode, event.action == KeyEvent.ACTION_DOWN)) return true
        return super.dispatchKeyEvent(event)
    }

    @Suppress("DEPRECATION")
    private fun screenSize(): Pair<Int, Int> {
        val metrics = DisplayMetrics()
        windowManager.defaultDisplay.getRealMetrics(metrics)
        return metrics.widthPixels to metrics.heightPixels
    }

    /** A cross on the legacy display, on a dark field so it reads over any screen. */
    private class TargetDrawable : Drawable() {
        private var x = 0f
        private var y = 0f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            strokeWidth = 4f
            style = Paint.Style.STROKE
        }

        fun move(x: Float, y: Float) {
            this.x = x
            this.y = y
            invalidateSelf()
        }

        override fun draw(canvas: Canvas) {
            canvas.drawColor(0xE6000000.toInt())
            val r = bounds.height() / 20f
            canvas.drawCircle(x, y, r / 2, paint)
            canvas.drawLine(x - r, y, x + r, y, paint)
            canvas.drawLine(x, y - r, x, y + r, paint)
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
