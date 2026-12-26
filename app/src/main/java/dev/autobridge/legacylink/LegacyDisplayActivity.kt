package dev.autobridge.legacylink

import android.app.Activity
import android.os.Bundle
import android.view.Display
import android.view.InputDevice
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import dev.autobridge.i18n.AppLocale

/**
 * AutoBridge's window on the legacy display. It is an activity of its own, not a Presentation tied
 * to a phone screen, so it stays up whatever the phone is showing, and AutoBridge's other screens
 * open on top of it on the same display.
 */
class LegacyDisplayActivity : Activity() {
    private var stage: LegacyStage? = null

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(AppLocale.rebase(newBase))
    }

    @Suppress("DEPRECATION") // Context.getDisplay() needs API 30.
    private val displayId: Int get() = windowManager.defaultDisplay.displayId

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Android moves a window to the phone when its display goes away; it has no business there.
        if (displayId == Display.DEFAULT_DISPLAY || !LegacyLink.config.active) {
            finish()
            return
        }
        setShowWhenLocked(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val view = LegacyStage(this, canOpenScreens = true)
        stage = view
        setContentView(view)
        hideSystemBars()
        LegacyLink.onWindowShown(this, displayId)
    }

    fun applyConfig() {
        stage?.rebuild()
    }

    override fun onStart() {
        super.onStart()
        stage?.start()
    }

    override fun onStop() {
        stage?.stop()
        super.onStop()
    }

    override fun onDestroy() {
        stage?.release()
        stage = null
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    /** A touch Android itself routed to this display gets the same calibration as a bridged one. */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val c = LegacyLink.config.calibration
        val view = window.decorView
        val native = event.device?.isExternal == true && event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)
        if (!native || c == TouchCalibration.IDENTITY || view.width == 0 || view.height == 0) {
            return super.dispatchTouchEvent(event)
        }
        val copy = MotionEvent.obtain(event)
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        copy.transform(android.graphics.Matrix().apply {
            setScale(1f / w, 1f / h)
            postConcat(android.graphics.Matrix().apply { setValues(floatArrayOf(c.a, c.b, c.c, c.d, c.e, c.f, 0f, 0f, 1f)) })
            postScale(w, h)
        })
        return super.dispatchTouchEvent(copy).also { copy.recycle() }
    }

    private fun hideSystemBars() {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
                android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }
}
