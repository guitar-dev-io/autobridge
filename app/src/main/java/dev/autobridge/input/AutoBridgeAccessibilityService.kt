package dev.autobridge.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.view.accessibility.AccessibilityEvent
import dev.autobridge.core.model.Feature
import dev.autobridge.core.policy.FeaturePolicy

class AutoBridgeAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile
        var instance: AutoBridgeAccessibilityService? = null
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    fun tap(x: Float, y: Float): Boolean {
        if (!FeaturePolicy.app.isAvailable(Feature.TOUCH)) return false
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun swipe(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long = 220): Boolean {
        if (!FeaturePolicy.app.isAvailable(Feature.TOUCH)) return false
        val path = Path().apply {
            moveTo(fromX, fromY)
            lineTo(toX, toY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs.coerceAtLeast(1L)))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    /** The finger [LiveDragController] holds down; only touched on its thread. */
    private var dragStroke: GestureDescription.StrokeDescription? = null

    /**
     * Sends one piece of a live drag and reports on [handler] whether it was delivered. Android
     * keeps the finger down between pieces only while each one starts exactly where the last one
     * ended, which is why the coordinates are whole pixels. The caller checks the policy: a drag
     * must still be lifted after the policy closes.
     */
    fun dragSegment(segment: LiveDrag.Segment, handler: Handler, done: (Boolean) -> Unit): Boolean {
        val path = Path().apply {
            moveTo(segment.fromX.toFloat(), segment.fromY.toFloat())
            if (segment.toX != segment.fromX || segment.toY != segment.fromY) {
                lineTo(segment.toX.toFloat(), segment.toY.toFloat())
            }
        }
        val stroke = if (segment.first) {
            GestureDescription.StrokeDescription(path, 0, segment.durationMs, !segment.last)
        } else {
            val held = dragStroke ?: return false
            held.continueStroke(path, 0, segment.durationMs, !segment.last)
        }
        dragStroke = stroke.takeUnless { segment.last }
        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) = done(true)
            override fun onCancelled(gestureDescription: GestureDescription?) = done(false)
        }
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), callback, handler)
    }

    fun longPress(x: Float, y: Float, durationMs: Long = 500): Boolean {
        if (!FeaturePolicy.app.isAvailable(Feature.TOUCH)) return false
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs.coerceAtLeast(500L)))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun twoFingerGesture(gesture: PinchGeometry.TwoFingerGesture, durationMs: Long = 200): Boolean {
        if (!FeaturePolicy.app.isAvailable(Feature.TOUCH)) return false
        val pathA = Path().apply {
            moveTo(gesture.aFromX, gesture.aFromY)
            lineTo(gesture.aToX, gesture.aToY)
        }
        val pathB = Path().apply {
            moveTo(gesture.bFromX, gesture.bFromY)
            lineTo(gesture.bToX, gesture.bToY)
        }
        val description = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(pathA, 0, durationMs.coerceAtLeast(1L)))
            .addStroke(GestureDescription.StrokeDescription(pathB, 0, durationMs.coerceAtLeast(1L)))
            .build()
        return dispatchGesture(description, null, null)
    }

    fun systemAction(action: InputBackend.SystemAction): Boolean {
        if (!FeaturePolicy.app.isAvailable(Feature.TOUCH)) return false
        val globalAction = when (action) {
            InputBackend.SystemAction.BACK -> GLOBAL_ACTION_BACK
            InputBackend.SystemAction.HOME -> GLOBAL_ACTION_HOME
            InputBackend.SystemAction.RECENTS -> GLOBAL_ACTION_RECENTS
        }
        return performGlobalAction(globalAction)
    }
}
