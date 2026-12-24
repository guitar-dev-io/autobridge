package dev.autobridge.boxmode.poc

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import dev.autobridge.boxmode.layout.BoxLayout
import dev.autobridge.design.CarLook
import kotlin.math.abs
import kotlin.math.roundToInt

/** A titled card with a full-screen button; subclasses fill [body]. Painted with AutoBridge's own car look. */
@SuppressLint("ViewConstructor")
abstract class PaneView(context: Context, val pane: Int, title: Int) : FrameLayout(context) {
    protected val look: CarLook = CarLook.current()
    protected val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val fullscreenButton = button(R.string.pane_fullscreen, primary = false) { BoxState.toggleFullscreen(pane) }

    init {
        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label(20f, look.text).apply { setText(title) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(fullscreenButton)
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(look.card)
                cornerRadius = dp(look.cardRadius).toFloat()
                if (look.hasCardEdge) setStroke(dp(1f), look.cardEdge)
            }
            setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
            addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(body, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        addView(card, LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    open fun update(layout: BoxLayout) {
        fullscreenButton.setText(if (layout.fullscreen == pane) R.string.pane_restore else R.string.pane_fullscreen)
        fullscreenButton.isEnabled = BoxState.mayTouch(pane)
        fullscreenButton.alpha = if (fullscreenButton.isEnabled) 1f else 0.4f
    }

    protected fun dp(value: Float): Int = (value * resources.displayMetrics.density).roundToInt()

    protected fun label(size: Float, color: Int) = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, look.text(size))
        setTextColor(color)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }

    protected fun button(text: Int, primary: Boolean, onClick: () -> Unit) = Button(context).apply {
        setText(text)
        isAllCaps = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, look.text(16f))
        setTextColor(if (primary) look.onAccent else look.text)
        minHeight = dp(56f)
        minimumHeight = dp(56f)
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(14f), 0, dp(14f), 0)
        stateListAnimator = null
        val shape = GradientDrawable().apply {
            setColor(if (primary) look.accent else look.control)
            cornerRadius = dp(look.buttonRadius).toFloat()
        }
        background = RippleDrawable(ColorStateList.valueOf(look.controlPressed), shape, null)
        setOnClickListener { onClick() }
    }
}

/** Clock, what the car reports, and the layout buttons. */
class DashboardPane(context: Context) : PaneView(context, BoxState.DASHBOARD, R.string.pane_dashboard) {
    private val speed = label(26f, look.text)
    private val parked = label(16f, look.textSecondary)
    private var layout: BoxLayout? = null

    init {
        // What does not fit in a small pane is cut from here, never from the buttons.
        val info = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        info.addView(TextClock(context).apply {
            format12Hour = "h:mm:ss"
            format24Hour = "HH:mm:ss"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, look.text(48f))
            setTextColor(look.accent)
            maxLines = 1
        })
        info.addView(speed)
        info.addView(parked)
        body.addView(info, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        body.addView(LinearLayout(context).apply {
            val share = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            addView(button(R.string.layout_next, primary = true) { layout?.let { BoxState.nextPreset(it.effectivePreset) } }, share)
            addView(View(context), LinearLayout.LayoutParams(dp(8f), 0))
            addView(button(R.string.layout_swap, primary = false, onClick = BoxState::swap), share)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    override fun update(layout: BoxLayout) {
        super.update(layout)
        this.layout = layout
        val metersPerSecond = BoxState.signals.speedMetersPerSecond
        speed.text = if (metersPerSecond == null) context.getString(R.string.speed_unknown)
        else context.getString(R.string.speed_kmh, abs(metersPerSecond * 3.6f).roundToInt())
        parked.setText(if (BoxState.parked) R.string.car_parked else R.string.car_not_parked)
        parked.setTextColor(if (BoxState.parked) look.good else look.warn)
    }
}

/** Plays a tone Box Mode makes itself. Other apps' sound would need capture consent and is not attempted. */
class AudioPane(context: Context) : PaneView(context, BoxState.AUDIO, R.string.pane_audio) {
    private val state = label(20f, look.textSecondary)
    private val toggle = button(R.string.tone_play, primary = true) { BoxState.onToneButton() }

    init {
        body.gravity = Gravity.CENTER_VERTICAL
        body.addView(state)
        body.addView(View(context), LinearLayout.LayoutParams(0, dp(16f)))
        body.addView(toggle, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    override fun update(layout: BoxLayout) {
        super.update(layout)
        val tone = BoxState.tone
        state.setText(
            when (tone) {
                Tone.NEEDS_CAR -> R.string.tone_needs_car
                Tone.READY -> R.string.tone_ready
                Tone.WAITING -> R.string.tone_waiting
                Tone.PLAYING -> R.string.tone_playing
            }
        )
        toggle.setText(if (tone == Tone.WAITING || tone == Tone.PLAYING) R.string.tone_stop else R.string.tone_play)
        toggle.isEnabled = tone != Tone.NEEDS_CAR
        toggle.alpha = if (toggle.isEnabled) 1f else 0.4f
    }
}

/** A drawing board. Parked only, and a direct view of touch accuracy: ink appears under the finger. */
class SketchPane(context: Context) : PaneView(context, BoxState.SKETCH, R.string.pane_sketch) {
    private val board = Board(context)
    private val locked = label(20f, look.warn).apply { setText(R.string.sketch_locked); gravity = Gravity.CENTER }

    init {
        body.addView(board, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        body.addView(locked, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    override fun update(layout: BoxLayout) {
        super.update(layout)
        val open = BoxState.mayTouch(pane)
        board.visibility = if (open) View.VISIBLE else View.GONE
        locked.visibility = if (open) View.GONE else View.VISIBLE
    }

    private inner class Board(context: Context) : View(context) {
        private val ink = Path()
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = look.accent
            style = Paint.Style.STROKE
            strokeWidth = dp(6f).toFloat()
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun onDraw(canvas: Canvas) = canvas.drawPath(ink, pen)

        @SuppressLint("ClickableViewAccessibility") // Drawing has no click to perform.
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    ink.moveTo(event.x, event.y)
                    ink.lineTo(event.x, event.y) // a tap leaves a dot
                }
                MotionEvent.ACTION_MOVE -> ink.lineTo(event.x, event.y)
            }
            invalidate()
            return true
        }
    }
}
