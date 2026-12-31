package dev.autobridge.duoscreen.input

import android.content.Context
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import dev.autobridge.duoscreen.DuoScreenController

/**
 * Feeds a window's own touches to the session. A gesture that begins on a pane goes to it finger by
 * finger ([DuoScreenController.onTouch]); any other (the drawn controls, the seam, arranging, panes
 * AutoBridge draws) is worked out here into the same four gestures a car host reports.
 */
class DuoScreenWindowTouch(context: Context, private val controller: DuoScreenController) {
    /** Whose gesture this is, settled as the first finger goes down and kept until the last lifts. */
    private var onPane = false

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        private var downX = 0
        private var downY = 0

        override fun onDown(event: MotionEvent): Boolean {
            downX = event.x.toInt()
            downY = event.y.toInt()
            return true
        }

        override fun onSingleTapUp(event: MotionEvent): Boolean {
            // Where the finger went down: it may have slid over a seam since.
            controller.onClick(downX, downY)
            return true
        }

        override fun onScroll(first: MotionEvent?, event: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            controller.onScroll(distanceX.toInt(), distanceY.toInt())
            return true
        }

        override fun onFling(first: MotionEvent?, event: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            controller.onFling(velocityX.toInt(), velocityY.toInt())
            return true
        }
    }).apply {
        // Nothing here has a long press, and with it on a drag that starts slowly is lost.
        setIsLongpressEnabled(false)
    }

    private val pinches = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            // Only arranging has a use for one; elsewhere it could reach the pane beside the gesture's.
            if (controller.mode == DuoScreenInputRouter.Mode.EDIT) {
                controller.onScale(detector.focusX.toInt(), detector.focusY.toInt(), detector.scaleFactor)
            }
            return true
        }
    })

    fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) onPane = controller.onTouch(event)
        else if (onPane) controller.onTouch(event)
        if (!onPane) {
            pinches.onTouchEvent(event)
            if (!pinches.isInProgress) gestures.onTouchEvent(event)
        }
        return true
    }
}
