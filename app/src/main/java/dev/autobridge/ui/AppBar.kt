package dev.autobridge.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.autobridge.ui.AutoBridgeDesign.dp

/**
 * When a page's bar is tall and when it is short, from the scroll alone. Plain numbers in px, so
 * it is tested without a device.
 *
 * It shortens after the finger has moved the page down by [travel] in one go and past [from], and
 * is tall again after the same distance back up, or near the top. A page that barely scrolls never
 * shortens it: the room it would give back is all the page had to scroll, and it would flicker.
 */
class AppBarState(private val travel: Int, private val from: Int, private val top: Int) {
    var collapsed = false
        private set
    private var last = 0
    private var run = 0

    /** Takes [y] as where the page is, without reading a gesture into how it got there. */
    fun settle(y: Int, collapsed: Boolean = this.collapsed) {
        this.collapsed = collapsed
        last = y
        run = 0
    }

    /** The finger moved the page to [y] of [range]; true when the bar has to change. */
    fun scrolled(y: Int, range: Int, gives: Int): Boolean {
        val step = y - last
        last = y
        run = if ((step > 0) == (run > 0)) run + step else step
        val next = when {
            collapsed && (y <= top || run <= -travel) -> false
            !collapsed && y > from && run >= travel && range > from + 2 * gives -> true
            else -> collapsed
        }
        if (next == collapsed) return false
        collapsed = next
        run = 0
        return true
    }
}

/**
 * The header [AutoBridgeDesign.header] builds. On a page that scrolls ([bind]) it shortens to one
 * line of title once the user is reading further down, and comes back when they turn round. Back
 * and the actions are always there, at the same size.
 */
class AppBar(context: Context) : LinearLayout(context) {
    lateinit var title: TextView
    var subtitle: TextView? = null
    var logo: View? = null

    /** The title's size at rest, in sp. */
    var titleSp = 26f

    private val state = AppBarState(travel = context.dp(22), from = context.dp(40), top = context.dp(10))
    private var padTop = 0
    private var padBottom = 0
    private var tall = 0
    private var moving: ValueAnimator? = null

    val collapsed: Boolean get() = state.collapsed

    init { gravity = Gravity.CENTER_VERTICAL }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (shown == 0f && fitLongestWord()) super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    /**
     * Two lines hold a long title, but a single word wider than the line would be cut in the middle
     * ("AutoB-ridge"), so the title gets as much smaller as that word needs. Thai is left alone: its
     * words are not separated by spaces and the line breaker finds them itself.
     */
    private fun fitLongestWord(): Boolean {
        val room = title.measuredWidth - title.compoundPaddingLeft - title.compoundPaddingRight
        val words = title.text.split(' ').filter { word -> word.none { it.code in 0x0E00..0x0E7F } }
        fun widest() = words.maxOfOrNull { title.paint.measureText(it) } ?: 0f
        if (room <= 0 || widest() <= room) return false
        // Stepped: with large text Android does not scale sp in a straight line.
        while (widest() > room && titleSp > MIN_TITLE_SP) {
            titleSp -= 1f
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, titleSp)
        }
        return true
    }

    /** Follows [scroll], which is the page's own scroll view. */
    fun bind(scroll: PageScrollView) {
        padTop = paddingTop
        padBottom = paddingBottom
        scroll.onMoved = { y, byUser ->
            // While the bar is moving it changes the page's own height, which is not the finger.
            if (!byUser || moving?.isRunning == true) state.settle(y) else {
                val range = (scroll.getChildAt(0)?.height ?: 0) - scroll.height
                val gives = height - context.dp(SHORT)
                if (state.scrolled(y, range, gives)) change(scroll)
            }
        }
    }

    /** Puts the bar in [collapsed] at once: a page rebuilt under the user, or restored. */
    fun restore(collapsed: Boolean, y: Int) {
        state.settle(y, collapsed)
        if (collapsed) apply(1f)
    }

    private fun change(scroll: PageScrollView) {
        moving?.cancel()
        val to = if (state.collapsed) 1f else 0f
        val start = shown
        moving = PhoneMotion.run({ t -> apply(start + (to - start) * t) }) { state.settle(scroll.scrollY) }
    }

    /** 0 is the tall bar, 1 the short one. */
    private var shown = 0f

    private fun apply(t: Float) {
        if (shown == 0f && t > 0f) tall = height
        shown = t
        fun between(a: Int, b: Int) = (a + (b - a) * t).toInt()
        setPadding(paddingLeft, between(padTop, context.dp(4)), paddingRight, between(padBottom, context.dp(4)))
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, titleSp + (minOf(titleSp, SHORT_TITLE_SP) - titleSp) * t)
        title.maxLines = if (t > 0.5f) 1 else 2
        subtitle?.let {
            it.alpha = 1f - t
            it.visibility = if (t > 0.6f) View.GONE else View.VISIBLE
        }
        minimumHeight = if (t == 1f) context.dp(SHORT) else 0
        // The height moves in a straight line instead of stepping when the caption goes.
        val from = tall
        layoutParams?.let { lp ->
            lp.height = if (t <= 0f || t >= 1f || from == 0) -2 else between(from, maxOf(context.dp(SHORT), 0))
            layoutParams = lp
        }
    }

    private companion object {
        const val SHORT = 56
        const val SHORT_TITLE_SP = 20f
        const val MIN_TITLE_SP = 11f
    }
}

/** The page's scroll view, telling a finger's scroll from one made by the app. */
class PageScrollView(context: Context) : ScrollView(context) {
    /** The new position, and whether the user's own drag or fling led to it. */
    var onMoved: ((y: Int, byUser: Boolean) -> Unit)? = null
    private var touched = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        touched = true
        return super.onInterceptTouchEvent(ev)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        touched = true
        return super.onTouchEvent(ev)
    }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        onMoved?.invoke(t, touched)
    }
}
