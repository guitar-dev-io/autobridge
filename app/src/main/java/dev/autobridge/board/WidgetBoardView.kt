package dev.autobridge.board

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import dev.autobridge.car.HomeDashboardLook
import dev.autobridge.obd.ObdSettings
import kotlin.math.roundToInt

/**
 * The editor's picture of the car screen, drawn by the car's own renderer at the car's pixel size
 * and scaled down, with the drag handling on top. Press a widget and drag to move it; drag the
 * round handle of the selected one to resize it. Both snap to the grid.
 */
internal class WidgetBoardView(context: Context) : View(context) {
    /** The car screen being previewed, in its own pixels. */
    class Screen(val width: Int, val height: Int, val dpi: Int)

    var board: WidgetBoard = WidgetBoard()
        set(value) {
            field = value
            if (selected !in value.widgets.indices) selected = -1
            invalidate()
        }

    var screen: Screen = Screen(800, 480, 160)
        set(value) {
            field = value
            requestLayout()
            invalidate()
        }

    var data: BoardData = BoardData()
    var emptyText: String = ""

    var selected: Int = -1
        private set(value) {
            if (field == value) return
            field = value
            onSelected(value)
        }

    var onSelected: (Int) -> Unit = {}
    /** A drag that changed something has ended. */
    var onArranged: (WidgetBoard) -> Unit = {}

    private val renderer = WidgetBoardRenderer(context)
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG)

    private var resizing = false
    private var dragged = false
    private var downX = 0f
    private var downY = 0f
    private var start: BoardWidget? = null

    fun select(index: Int) {
        selected = if (index in board.widgets.indices) index else -1
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(width, width * screen.height / screen.width)
    }

    /** View pixels per car pixel. */
    private val scale: Float get() = width / screen.width.toFloat()

    private fun area() = BoardRect(0f, 0f, screen.width.toFloat(), screen.height.toFloat())

    override fun onDraw(canvas: Canvas) {
        if (width == 0) return
        val look = HomeDashboardLook.current()
        canvas.save()
        canvas.scale(scale, scale)
        canvas.clipRect(0f, 0f, screen.width.toFloat(), screen.height.toFloat())
        renderer.draw(
            canvas, area(),
            WidgetBoardRenderer.Frame(board, data, look, ObdSettings.style(context), screen.dpi / 160f, emptyText)
        )
        canvas.restore()

        val d = resources.displayMetrics.density
        // The edge of the car's screen, and while dragging the grid that widgets snap to.
        mark.style = Paint.Style.STROKE
        mark.strokeWidth = d
        mark.color = look.textTertiary
        canvas.drawRect(d / 2, d / 2, width - d / 2, height - d / 2, mark)
        if (start != null) {
            mark.color = look.palette.hairline
            for (x in 1 until WidgetBoard.COLUMNS) {
                val at = width * x / WidgetBoard.COLUMNS.toFloat()
                canvas.drawLine(at, 0f, at, height.toFloat(), mark)
            }
            for (y in 1 until WidgetBoard.ROWS) {
                val at = height * y / WidgetBoard.ROWS.toFloat()
                canvas.drawLine(0f, at, width.toFloat(), at, mark)
            }
        }

        val widget = board.widgets.getOrNull(selected) ?: return
        val card = renderer.card(WidgetBoard.rect(area(), widget), screen.dpi / 160f)
        mark.style = Paint.Style.STROKE
        mark.strokeWidth = 3f * d
        mark.color = look.accent
        canvas.drawRoundRect(
            card.left * scale, card.top * scale, card.right * scale, card.bottom * scale,
            8f * d, 8f * d, mark
        )
        mark.style = Paint.Style.FILL
        canvas.drawCircle(card.right * scale - HANDLE_INSET_DP * d, card.bottom * scale - HANDLE_INSET_DP * d, 9f * d, mark)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (width == 0) return false
        val cellWidth = width / WidgetBoard.COLUMNS.toFloat()
        val cellHeight = height / WidgetBoard.ROWS.toFloat()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                dragged = false
                resizing = onHandle(event.x, event.y)
                if (!resizing) {
                    val cx = (event.x / cellWidth).toInt().coerceIn(0, WidgetBoard.COLUMNS - 1)
                    val cy = (event.y / cellHeight).toInt().coerceIn(0, WidgetBoard.ROWS - 1)
                    selected = board.at(cx, cy)
                }
                start = board.widgets.getOrNull(selected)
                invalidate()
                // Empty space is left to the page, so it can still be scrolled from there.
                if (start != null) parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val from = start ?: return true
                val dx = ((event.x - downX) / cellWidth).roundToInt()
                val dy = ((event.y - downY) / cellHeight).roundToInt()
                val now = board.widgets.getOrNull(selected) ?: return true
                val next = if (resizing) {
                    board.resize(selected, from.w + dx, from.h + dy)
                } else if (from.x + dx != now.x || from.y + dy != now.y) {
                    board.move(selected, from.x + dx, from.y + dy)
                } else null
                if (next != null && next != board) {
                    // A swap moves the neighbour into this one's start, so later moves measure from here.
                    board = next
                    dragged = true
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                start = null
                invalidate()
                if (dragged) onArranged(board)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun onHandle(x: Float, y: Float): Boolean {
        val widget = board.widgets.getOrNull(selected) ?: return false
        val card = renderer.card(WidgetBoard.rect(area(), widget), screen.dpi / 160f)
        val d = resources.displayMetrics.density
        val dx = x - (card.right * scale - HANDLE_INSET_DP * d)
        val dy = y - (card.bottom * scale - HANDLE_INSET_DP * d)
        val reach = HANDLE_REACH_DP * d
        return dx * dx + dy * dy <= reach * reach
    }

    private companion object {
        const val HANDLE_INSET_DP = 12f
        const val HANDLE_REACH_DP = 26f
    }
}
