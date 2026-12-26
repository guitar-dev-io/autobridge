package dev.autobridge.legacylink

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.duoscreen.DuoScreenController
import dev.autobridge.duoscreen.DuoScreenHost
import dev.autobridge.duoscreen.layout.DuoScreenPreset
import dev.autobridge.duoscreen.system.DuoScreenOps

/**
 * The existing Duo Screen session on the legacy display: the same [DuoScreenController], given this
 * window's Surface and gestures where the car screen gives it the host's. **Experimental.**
 *
 * Duo Screen's own requirement is unchanged: other apps in the panes need Shizuku, root or ADB.
 * Without one it shows its setup card, and LegacyLink's own split remains the no-privilege choice.
 * There is one Duo Screen session in the process, so it cannot run here and on Android Auto at once.
 */
class LegacyDuoScreenActivity : Activity() {
    private lateinit var controller: DuoScreenController
    private var attached = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        controller = DuoScreenHost.controller(this)
        controller.chromeListener = object : DuoScreenController.ChromeListener {
            override fun onPresetChanged(preset: DuoScreenPreset) = toast(preset.label(this@LegacyDuoScreenActivity))
            override fun onChangeAppRequested(paneId: Int) = toast(getString(R.string.legacy_duo_pick_on_phone))
            override fun onKeyboardRequested(paneId: Int) = toast(getString(R.string.legacy_not_available))
        }
        val surface = SurfaceView(this)
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = Unit

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                attached = controller.start(
                    holder.surface, width, height, resources.displayMetrics.densityDpi, listOf(null, null),
                )
                if (attached) controller.applyStoredSettings()
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (attached) controller.detach()
                attached = false
            }
        })
        setContentView(surface)
        DuoScreenOps.prepare(this) { DuoScreenHost.onBackendReady() }
    }

    /** The four gestures a car host's SurfaceCallback reports, from this window's events. */
    private val gestures by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                controller.onClick(e.x.toInt(), e.y.toInt())
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                controller.onScroll(distanceX.toInt(), distanceY.toInt())
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                controller.onFling(velocityX.toInt(), velocityY.toInt())
                return true
            }
        })
    }

    private val scaleGestures by lazy {
        ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                controller.onScale(detector.focusX.toInt(), detector.focusY.toInt(), detector.scaleFactor)
                return true
            }
        })
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!attached) return super.onTouchEvent(event)
        scaleGestures.onTouchEvent(event)
        if (!scaleGestures.isInProgress) gestures.onTouchEvent(event)
        return true
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        controller.chromeListener = null
        DuoScreenHost.onScreenGone()
        super.onDestroy()
    }
}
