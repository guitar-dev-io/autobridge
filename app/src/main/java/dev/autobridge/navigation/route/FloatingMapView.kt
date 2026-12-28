package dev.autobridge.navigation.route

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Canvas
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The floating map over a phone page: tap opens the map, drag moves it and it snaps to a corner.
 * It takes only the touches that start on it, so the page underneath works as before.
 */
@SuppressLint("ViewConstructor")
class FloatingMapView private constructor(private val activity: Activity) : View(activity) {
    private val floating = FloatingMap(activity, "phone") { invalidate() }
    private var feed: MapPanelFeed? = null
    private var scope = MainScope()
    private var dragged: FloatingWindow.Box? = null
    private var downX = 0f
    private var downY = 0f
    private var start: FloatingWindow.Box? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        scope = MainScope()
        val source = MapPanelFeed(activity) { it.mapEnabled && it.floatingMap }
        feed = source
        scope.launch {
            combine(NativeNavigation.session.state, RouteSettings.config, source.changes, NavigationMapActivity.pip) { _, _, _, _ -> }
                .collect { invalidate() }
        }
    }

    override fun onDetachedFromWindow() {
        scope.cancel()
        feed?.close()
        feed = null
        super.onDetachedFromWindow()
    }

    /** What the system bars leave free, with room kept for a page's own header and bottom bar. */
    private fun area(): Rect {
        val bars = ViewCompat.getRootWindowInsets(this)?.getInsets(WindowInsetsCompat.Type.systemBars())
        val bar = (72 * resources.displayMetrics.density).toInt()
        return Rect(bars?.left ?: 0, (bars?.top ?: 0) + bar, width - (bars?.right ?: 0), height - (bars?.bottom ?: 0) - bar)
    }

    /** Somebody is typing: the little that is left of the page is theirs. */
    private fun typing() = ViewCompat.getRootWindowInsets(this)?.isVisible(WindowInsetsCompat.Type.ime()) == true

    override fun onDraw(canvas: Canvas) {
        if (NavigationMapActivity.pip.value || typing()) return floating.hide()
        floating.draw(canvas, area(), resources.displayMetrics.density, feed?.let { f -> f::picture }, dragged)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (NavigationMapActivity.pip.value || floating.hit(event.x, event.y) == FloatingMap.Hit.NONE) return false
                downX = event.x
                downY = event.y
                start = floating.box
            }
            MotionEvent.ACTION_MOVE -> {
                val from = start ?: return false
                val dx = event.x - downX
                val dy = event.y - downY
                if (dragged != null || dx * dx + dy * dy > ViewConfiguration.get(context).scaledTouchSlop.let { it * it }) {
                    dragged = from.copy(left = from.left + dx.toInt(), top = from.top + dy.toInt())
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP -> {
                val moved = dragged
                dragged = null
                if (moved != null) {
                    val free = area()
                    floating.state = floating.state.copy(corner = FloatingWindow.snap(
                        FloatingWindow.Box(free.left, free.top, free.width(), free.height()),
                        moved.left + moved.width / 2f, moved.top + moved.height / 2f
                    ))
                } else when (val hit = floating.hit(event.x, event.y)) {
                    FloatingMap.Hit.OPEN -> activity.startActivity(NavigationMapActivity.intent(activity))
                    else -> floating.apply(hit)
                }
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                dragged = null
                invalidate()
            }
        }
        return true
    }

    companion object {
        fun attach(activity: Activity): FloatingMapView = FloatingMapView(activity).also {
            (activity.window.decorView as ViewGroup).addView(it, ViewGroup.LayoutParams(-1, -1))
        }

        fun detach(view: FloatingMapView?) {
            (view?.parent as? ViewGroup)?.removeView(view)
        }
    }
}
