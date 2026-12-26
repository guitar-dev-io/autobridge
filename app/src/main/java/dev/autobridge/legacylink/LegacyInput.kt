package dev.autobridge.legacylink

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.graphics.PixelFormat
import android.graphics.ColorFilter
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import dev.autobridge.logging.StructuredLog

/** An input device that could be a head unit's touch screen, pointer or buttons. */
data class LegacyInputDevice(val id: Int, val name: String, val touch: Boolean, val pointer: Boolean, val keys: Boolean)

/**
 * Carries input to the window on the legacy display, by dispatching events into AutoBridge's own
 * views. Nothing is injected into Android or into another app, so no permission is involved.
 *
 * Two ways in: [forward] takes a MotionEvent Android delivered to the phone's capture screen (a
 * Bluetooth or USB HID device Android routes to the phone's display), and [frame] takes contacts
 * from the simulator. Both go through the same calibration and end in the same dispatch.
 */
object LegacyInput {
    private const val TAG = "LEGACYLINK_INPUT"
    private const val LOG_SIZE = 50

    private val tracker = ContactTracker()
    private var downTime = 0L
    private val events = ArrayDeque<String>()

    /** While set, the next taps are calibration samples (raw fractions) and reach no view. */
    var calibrationSink: ((Float, Float) -> Unit)? = null

    var delivered = 0L
        private set

    fun recentEvents(): List<String> = events.toList()

    fun devices(): List<LegacyInputDevice> = InputDevice.getDeviceIds().toList().mapNotNull { id ->
        val device = InputDevice.getDevice(id) ?: return@mapNotNull null
        if (device.isVirtual || !device.isExternal) return@mapNotNull null
        val touch = device.supportsSource(InputDevice.SOURCE_TOUCHSCREEN)
        val pointer = device.supportsSource(InputDevice.SOURCE_MOUSE) || device.supportsSource(InputDevice.SOURCE_TOUCHPAD)
        val keys = device.supportsSource(InputDevice.SOURCE_KEYBOARD) || device.supportsSource(InputDevice.SOURCE_DPAD)
        if (!touch && !pointer && !keys) return@mapNotNull null
        LegacyInputDevice(id, device.name, touch, pointer, keys)
    }

    /** Whether [event] comes from a device that is not part of the phone. */
    fun isExternal(event: MotionEvent): Boolean =
        event.device?.isExternal == true || event.isFromSource(InputDevice.SOURCE_MOUSE)

    /**
     * An event from the capture screen, [captureWidth] x [captureHeight] being the whole phone
     * display, which is what Android stretches an unassigned touch screen across. Uses raw screen
     * coordinates. True when it was taken.
     */
    fun forward(event: MotionEvent, captureWidth: Int, captureHeight: Int): Boolean {
        if (captureWidth <= 0 || captureHeight <= 0) return false
        val copy = MotionEvent.obtain(event)
        // getRawX is the first pointer's screen position; getX is its window position.
        copy.offsetLocation(event.rawX - event.x, event.rawY - event.y)
        val toFraction = Matrix().apply { setScale(1f / captureWidth, 1f / captureHeight) }
        copy.transform(toFraction)
        dispatchFraction(copy)
        copy.recycle()
        return true
    }

    /** One frame of contacts, as fractions of the legacy device's surface. */
    fun frame(contacts: List<Contact>) = tracker.update(contacts).forEach(::step)

    fun cancel() = tracker.cancel().forEach(::step)

    fun key(keyCode: Int, down: Boolean): Boolean {
        val window = LegacyLink.topWindow ?: return false
        val action = if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
        log("key ${KeyEvent.keyCodeToString(keyCode)} ${if (down) "down" else "up"}")
        // Back is not delivered through dispatchKeyEvent to every activity, so ask for it directly.
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            @Suppress("DEPRECATION", "GestureBackNavigation")
            if (!down) window.onBackPressed()
            return true
        }
        return window.dispatchKeyEvent(KeyEvent(action, keyCode))
    }

    fun reset() {
        tracker.cancel()
        calibrationSink = null
        hideCursor()
        events.clear()
        delivered = 0
    }

    private fun step(step: TouchStep) {
        val now = SystemClock.uptimeMillis()
        if (step.action == TouchAction.DOWN) downTime = now
        val action = when (step.action) {
            TouchAction.DOWN -> MotionEvent.ACTION_DOWN
            TouchAction.UP -> MotionEvent.ACTION_UP
            TouchAction.MOVE -> MotionEvent.ACTION_MOVE
            TouchAction.CANCEL -> MotionEvent.ACTION_CANCEL
            TouchAction.POINTER_DOWN ->
                MotionEvent.ACTION_POINTER_DOWN or (step.actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            TouchAction.POINTER_UP ->
                MotionEvent.ACTION_POINTER_UP or (step.actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        }
        val properties = Array(step.pointers.size) { i ->
            MotionEvent.PointerProperties().apply {
                id = step.pointers[i].id
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(step.pointers.size) { i ->
            MotionEvent.PointerCoords().apply {
                x = step.pointers[i].x
                y = step.pointers[i].y
                pressure = 1f
                size = 1f
            }
        }
        val event = MotionEvent.obtain(
            downTime, now, action, step.pointers.size, properties, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        dispatchFraction(event)
        event.recycle()
    }

    /** [event] is in fractions (0..1) of the device: calibrate, scale to the window, dispatch. */
    private fun dispatchFraction(event: MotionEvent) {
        val sink = calibrationSink
        if (sink != null) {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) sink(event.x, event.y)
            return
        }
        val window = LegacyLink.topWindow ?: return
        val view: View = window.window.decorView
        if (view.width <= 0 || view.height <= 0) return

        val c = LegacyLink.config.calibration
        val matrix = Matrix().apply { setValues(floatArrayOf(c.a, c.b, c.c, c.d, c.e, c.f, 0f, 0f, 1f)) }
        matrix.postScale(view.width.toFloat(), view.height.toFloat())
        event.transform(matrix)

        if (event.actionMasked != MotionEvent.ACTION_MOVE && event.actionMasked != MotionEvent.ACTION_HOVER_MOVE) {
            log("${MotionEvent.actionToString(event.action)} ${event.x.toInt()},${event.y.toInt()} pointers=${event.pointerCount}")
        }
        val hover = event.actionMasked == MotionEvent.ACTION_HOVER_MOVE ||
            event.actionMasked == MotionEvent.ACTION_HOVER_ENTER ||
            event.actionMasked == MotionEvent.ACTION_HOVER_EXIT
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) showCursor(view, event.x, event.y)
        if (hover) view.dispatchGenericMotionEvent(event) else view.dispatchTouchEvent(event)
        delivered++
    }

    private val cursor = CursorDrawable()
    private var cursorHost: View? = null

    /** Lets go of the window the cursor was drawn on. */
    fun hideCursor() {
        cursorHost?.overlay?.remove(cursor)
        cursorHost = null
    }

    private fun showCursor(view: View, x: Float, y: Float) {
        if (cursorHost !== view) {
            cursorHost?.overlay?.remove(cursor)
            view.overlay.add(cursor)
            cursorHost = view
        }
        val r = (view.height / 60).coerceAtLeast(6)
        cursor.setBounds(x.toInt() - r, y.toInt() - r, x.toInt() + r, y.toInt() + r)
        view.invalidate()
    }

    private fun log(line: String) {
        events.addLast(line)
        while (events.size > LOG_SIZE) events.removeFirst()
        StructuredLog.d(TAG, line)
    }

    private class CursorDrawable : Drawable() {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFFFFFF.toInt() }
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF000000.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }

        override fun draw(canvas: Canvas) {
            val r = bounds.width() / 2f
            canvas.drawCircle(bounds.exactCenterX(), bounds.exactCenterY(), r, fill)
            canvas.drawCircle(bounds.exactCenterX(), bounds.exactCenterY(), r, edge)
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
