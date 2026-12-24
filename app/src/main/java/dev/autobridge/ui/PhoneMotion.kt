package dev.autobridge.ui

import android.animation.ObjectAnimator
import android.animation.StateListAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.ImageView
import dev.autobridge.design.ThemeHolder
import dev.autobridge.ui.AutoBridgeDesign.dp

/**
 * The phone's motion, in one place: short, on the view already built, and never waited for. How
 * long a transition takes is the preset's ([dev.autobridge.design.PresetStyle.motionMs]).
 *
 * Phone only. The car surfaces are drawn by their own renderers and do not move. With "Remove
 * animations" on in Android nothing here runs and every view is simply in its final state.
 */
object PhoneMotion {
    private val EASE = PathInterpolator(0.2f, 0f, 0f, 1f)
    private const val FADED = 0.62f
    private const val SHIFT_DP = 10
    private const val PRESS_MS = 120L

    val enabled: Boolean get() = ValueAnimator.areAnimatorsEnabled()

    val durationMs: Long get() = ThemeHolder.palette.style.motionMs.toLong()

    /** A page arriving in place of another: from the end edge going deeper, from the start edge going back. */
    fun sharedAxis(page: View, forward: Boolean) {
        if (!enabled) return
        val rtl = page.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val shift = page.context.dp(SHIFT_DP).toFloat()
        page.alpha = FADED
        page.translationX = if (forward != rtl) shift else -shift
        page.animate().alpha(1f).translationX(0f).setDuration(durationMs).setInterpolator(EASE).start()
    }

    /** A card or button that gives a little under the finger. Drawing only: its hit area stays. */
    fun press(view: View) {
        fun scale(to: Float) = ObjectAnimator.ofPropertyValuesHolder(
            view, PropertyValuesHolder.ofFloat(View.SCALE_X, to), PropertyValuesHolder.ofFloat(View.SCALE_Y, to)
        ).setDuration(PRESS_MS)
        view.stateListAnimator = StateListAnimator().apply {
            addState(intArrayOf(android.R.attr.state_pressed), scale(0.98f))
            addState(intArrayOf(), scale(1f))
        }
    }

    /** Runs [frame] from 0 to 1, or once with 1 when motion is off. [end] follows either way. */
    fun run(frame: (Float) -> Unit, end: () -> Unit = {}): ValueAnimator? {
        if (!enabled) {
            frame(1f)
            end()
            return null
        }
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = EASE
            addUpdateListener { frame(it.animatedValue as Float) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) = end()
            })
            start()
        }
    }

    // ------------------------------------------------------------------------- look changes

    private var before: Bitmap? = null
    private var beforeLight = false

    /** Keeps a picture of [activity] as it looks now, for [revealLook] after it has been recreated. */
    fun rememberLook(activity: Activity) {
        before = null
        if (!enabled) return
        val content = activity.findViewById<View>(android.R.id.content) ?: return
        if (content.width <= 0 || content.height <= 0) return
        beforeLight = ThemeHolder.palette.isLight
        // Half size is enough for a picture that is fading out, at a quarter of the memory.
        before = runCatching {
            Bitmap.createBitmap(content.width / 2, content.height / 2, Bitmap.Config.ARGB_8888).also {
                content.draw(Canvas(it).apply { scale(0.5f, 0.5f) })
            }
        }.getOrNull()
    }

    /**
     * Fades the old look out over the new one. Only between two light looks or two dark ones: a
     * crossfade between light and dark passes through a grey that reads as a flash.
     */
    fun revealLook(activity: Activity) {
        val picture = before ?: return
        before = null
        if (!enabled || beforeLight != ThemeHolder.palette.isLight) return
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        val cover = ImageView(activity).apply {
            setImageBitmap(picture)
            scaleType = ImageView.ScaleType.FIT_XY
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        root.addView(cover, ViewGroup.LayoutParams(-1, -1))
        cover.animate().alpha(0f).setDuration(durationMs).setInterpolator(EASE).withEndAction { root.removeView(cover) }.start()
    }
}
