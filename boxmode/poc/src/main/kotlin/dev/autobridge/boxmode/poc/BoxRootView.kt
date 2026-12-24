package dev.autobridge.boxmode.poc

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import dev.autobridge.boxmode.input.BoxTouchRouter
import dev.autobridge.boxmode.input.CarTouch
import dev.autobridge.boxmode.input.PaneTouch
import dev.autobridge.boxmode.input.TouchAction
import dev.autobridge.boxmode.input.TouchPoint
import dev.autobridge.boxmode.layout.BoxLayout
import dev.autobridge.boxmode.layout.BoxScreen
import dev.autobridge.design.CarLook

/**
 * The Box Mode screen: places the panes and routes touch to them. The same view is the car's
 * screen and the phone's preview; only [onCarTouch] and the view's own touch events differ in where
 * the fingers come from, and both go through the one router and its parked-only check.
 */
@SuppressLint("ViewConstructor")
class BoxRootView(context: Context, private val densityDpi: Int) : ViewGroup(context) {
    private val gap = (6 * densityDpi / 160f).toInt()
    private val panes: Map<Int, PaneView> = listOf(DashboardPane(context), AudioPane(context), SketchPane(context)).associateBy { it.pane }
    private val fingers = HashMap<Int, PaneFingers>()
    private val router = BoxTouchRouter { touch -> fingers.getOrPut(touch.pane) { PaneFingers(panes.getValue(touch.pane)) }.on(touch) }
    private val refresh: () -> Unit = ::refresh
    private var shown: BoxLayout? = null

    init {
        setBackgroundColor(CarLook.current().background)
        panes.values.forEach(::addView)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        BoxState.observe(refresh)
        refresh()
    }

    override fun onDetachedFromWindow() {
        BoxState.unobserve(refresh)
        router.cancelAll()
        super.onDetachedFromWindow()
    }

    fun onCarTouch(touch: CarTouch) {
        router.onTouch(touch, shown ?: return, BoxState::mayTouch)
    }

    private fun refresh() {
        if (width == 0 || height == 0) return
        val next = BoxState.layoutFor(BoxScreen(width, height, densityDpi))
        if (next != shown) {
            // A finger must not carry on in a pane that has just moved under it.
            router.cancelAll()
            shown = next
            requestLayout()
        }
        panes.values.forEach { it.update(next) }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        post(refresh)
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(widthSpec), MeasureSpec.getSize(heightSpec))

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val layout = shown ?: return
        for ((id, view) in panes) {
            val rect = layout.panes.pane(id)?.rect
            view.visibility = if (rect == null) View.GONE else View.VISIBLE
            if (rect == null) continue
            // The gap is padding, so a pane's touch coordinates start at its rect, as the router's do.
            view.setPadding(gap, gap, gap, gap)
            view.measure(
                MeasureSpec.makeMeasureSpec(rect.width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(rect.height, MeasureSpec.EXACTLY)
            )
            view.layout(rect.left, rect.top, rect.left + rect.width, rect.top + rect.height)
        }
    }

    // --- The phone's own fingers, for the preview -----------------------------------------------

    override fun onInterceptTouchEvent(event: MotionEvent) = true

    @SuppressLint("ClickableViewAccessibility") // The panes' own buttons perform the clicks.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> TouchAction.DOWN
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> TouchAction.UP
            MotionEvent.ACTION_MOVE -> TouchAction.MOVE
            else -> TouchAction.CANCEL
        }
        val points = List(event.pointerCount) { TouchPoint(event.getPointerId(it), event.getX(it).toInt(), event.getY(it).toInt()) }
        onCarTouch(CarTouch(action, points, event.actionIndex))
        return true
    }
}

/** Turns one pane's routed fingers into ordinary MotionEvents for that pane's own views. */
private class PaneFingers(private val target: View) {
    private val down = LinkedHashMap<Int, PaneTouch>()
    private var downTime = 0L

    fun on(touch: PaneTouch) {
        when (touch.action) {
            TouchAction.DOWN -> {
                if (down.isEmpty()) downTime = SystemClock.uptimeMillis()
                down[touch.pointer] = touch
                send(if (down.size == 1) MotionEvent.ACTION_DOWN else indexed(MotionEvent.ACTION_POINTER_DOWN, touch))
            }
            TouchAction.MOVE -> {
                down[touch.pointer] = touch
                send(MotionEvent.ACTION_MOVE)
            }
            TouchAction.UP -> {
                down[touch.pointer] = touch
                send(if (down.size == 1) MotionEvent.ACTION_UP else indexed(MotionEvent.ACTION_POINTER_UP, touch))
                down -= touch.pointer
            }
            // Cancelling one finger cancels the pane's gesture: views have no partial cancel.
            TouchAction.CANCEL -> if (touch.pointer in down) {
                send(MotionEvent.ACTION_CANCEL)
                down.clear()
            }
        }
    }

    private fun indexed(action: Int, touch: PaneTouch) =
        action or (down.keys.indexOf(touch.pointer) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)

    private fun send(action: Int) {
        val points = down.values.toList()
        val event = MotionEvent.obtain(
            downTime, SystemClock.uptimeMillis(), action, points.size,
            Array(points.size) { i -> MotionEvent.PointerProperties().apply { id = points[i].pointer; toolType = MotionEvent.TOOL_TYPE_FINGER } },
            Array(points.size) { i -> MotionEvent.PointerCoords().apply { x = points[i].x.toFloat(); y = points[i].y.toFloat(); pressure = 1f; size = 1f } },
            0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0
        )
        target.dispatchTouchEvent(event)
        event.recycle()
    }
}
