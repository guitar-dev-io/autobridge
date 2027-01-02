package dev.autobridge.ui

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.TextView
import dev.autobridge.R
import dev.autobridge.browser.CappedLinearLayout
import dev.autobridge.browser.CarMenuList
import dev.autobridge.ui.AutoBridgeDesign.dp

/**
 * The card that slides up from the bottom for a pick: a drag handle, a title with ✕, one view that
 * takes the room that is left (and scrolls itself), and optional buttons under it. Dragging the
 * header down, ✕, a tap outside and Back all close it without choosing.
 *
 * It floats off every edge, so it looks the same whatever the navigation bar takes, and stops
 * growing at [MAX_WIDTH] so it stays a card on a tablet, a wide car screen or a sideways phone.
 */
class BottomSheet(private val context: Context, private val title: CharSequence, private val caption: CharSequence = "") {
    private val dialog = Dialog(context)
    /** Set for a sheet with a text field, which has to stay above the keyboard. */
    var resizesForKeyboard = false
    private val buttons = ArrayList<View>()

    val isShowing: Boolean get() = dialog.isShowing

    fun dismiss() = dialog.dismiss()

    fun onDismiss(action: () -> Unit) = apply { dialog.setOnDismissListener { action() } }

    /** A text button under the content. With [closes] off the sheet stays, for a step that asks first. */
    fun button(label: String, closes: Boolean = true, onClick: () -> Unit) = apply {
        buttons += TextView(context).apply {
            text = label
            textSize = 15f
            gravity = Gravity.CENTER
            minHeight = context.dp(54)
            setTextColor(AutoBridgeDesign.ACCENT)
            typeface = AppFonts.medium()
            background = ripple()
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (closes) dialog.dismiss()
                onClick()
            }
        }
    }

    fun show(content: View) {
        val panel = CappedLinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = AutoBridgeDesign.surface(context, AutoBridgeDesign.SURFACE, 28)
            // Keeps the rows and their ripples inside the rounded corners.
            clipToOutline = true
        }
        val header = header()
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))
        // Weighted, so a long list gives way to the header and buttons when the height is capped.
        panel.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        if (buttons.isNotEmpty()) {
            panel.addView(SettingsUi.divider(context))
            buttons.forEach { panel.addView(it, LinearLayout.LayoutParams(-1, -2)) }
        }

        val margin = context.dp(10)
        val frame = LinearLayout(context).apply {
            setPadding(margin, 0, margin, margin)
            addView(panel, LinearLayout.LayoutParams(-1, -2))
        }
        // Named even without a title bar: it is what a screen reader says when the sheet opens.
        dialog.setTitle(title)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(frame)
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            val room = context.resources.displayMetrics.widthPixels
            val widest = context.dp(MAX_WIDTH)
            setLayout(if (room > widest) widest else ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.55f)
            setWindowAnimations(android.R.style.Animation_InputMethod)
            // Hidden until the field is tapped: most picks are made without typing.
            if (resizesForKeyboard) setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
            )
        }
        CarMenuList.dragToClose(header, panel) { dialog.dismiss() }
        dialog.show()
    }

    private fun header(): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(24), context.dp(10), context.dp(16), context.dp(10))
        addView(View(context).apply {
            background = AutoBridgeDesign.surface(context, AutoBridgeDesign.tint(AutoBridgeDesign.TEXT_MUTED, 0.45f), 3, Color.TRANSPARENT)
        }, LinearLayout.LayoutParams(context.dp(36), context.dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            // The paddings differ to seat ✕ at the edge; this keeps the handle centred on the card.
            marginEnd = context.dp(8)
            bottomMargin = context.dp(10)
        })
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            // Beside a caption the ✕ stays level with the title.
            gravity = if (caption.isEmpty()) Gravity.CENTER_VERTICAL else Gravity.TOP
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                if (caption.isNotEmpty()) setPadding(0, context.dp(9), 0, 0)
                addView(TextView(context).apply {
                    text = title
                    textSize = 20f
                    setTextColor(AutoBridgeDesign.TEXT)
                    typeface = AppFonts.bold()
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })
                if (caption.isNotEmpty()) addView(TextView(context).apply {
                    text = caption
                    textSize = 13f
                    setTextColor(AutoBridgeDesign.TEXT_MUTED)
                    setPadding(0, context.dp(4), 0, 0)
                })
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = context.dp(12) })
            addView(closeIcon(context, context.getString(R.string.action_close), disc = true) { dialog.dismiss() },
                LinearLayout.LayoutParams(context.dp(48), context.dp(48)))
        }, LinearLayout.LayoutParams(-1, -2))
    }

    companion object {
        private const val MAX_WIDTH = 560

        /**
         * The ✕ of the header, on a [disc] like the page's back button, and of a row that can be
         * removed: a 48dp target round a small glyph.
         */
        internal fun closeIcon(context: Context, description: String, disc: Boolean = false, onClick: () -> Unit): View = ImageView(context).apply {
            setImageResource(R.drawable.ic_browser_close)
            setColorFilter(AutoBridgeDesign.TEXT_MUTED)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = description
            // The disc is drawn smaller than the target, so it does not outweigh the title.
            val edge = context.dp(4)
            background = RippleDrawable(
                ColorStateList.valueOf(AutoBridgeDesign.tint(AutoBridgeDesign.TEXT, 0.12f)),
                InsetDrawable(
                    AutoBridgeDesign.surface(
                        context, if (disc) AutoBridgeDesign.SURFACE_RAISED else Color.TRANSPARENT, 20, Color.TRANSPARENT, exact = true
                    ), edge
                ),
                InsetDrawable(AutoBridgeDesign.surface(context, Color.WHITE, 20, Color.TRANSPARENT, exact = true), edge)
            )
            // After the background, which brings the inset's own padding.
            val inset = context.dp(15)
            setPadding(inset, inset, inset, inset)
            setOnClickListener { onClick() }
        }

        internal fun ripple() = RippleDrawable(
            ColorStateList.valueOf(AutoBridgeDesign.tint(AutoBridgeDesign.TEXT, 0.12f)), null, ColorDrawable(Color.WHITE)
        )
    }
}

/**
 * A list to pick from, in a [BottomSheet]. The app's one picker: settings choices, "what to do with
 * this" menus and lists that grow while open, instead of an `AlertDialog` with items.
 *
 * Use [choose] for one value out of several, [menu] for actions, and the class itself for the rest.
 * Yes/no questions and forms stay dialogs.
 */
class ListSheet(private val context: Context, title: CharSequence, caption: CharSequence = "") {

    /** How a row says it is the current one: not at all, one of many, or ticked on its own. */
    enum class Mark { NONE, ONE, MANY }

    class Item(
        val title: CharSequence,
        val caption: CharSequence = "",
        val mark: Mark = Mark.NONE,
        val selected: Boolean = false,
        /** Drawn in the warning colour: deletes something. */
        val danger: Boolean = false,
        /** Shows ✕ at the end of the row, and answers a long press. */
        val onRemove: (() -> Unit)? = null,
        val onClick: () -> Unit,
    )

    private val sheet = BottomSheet(context, title, caption)
    private var items: List<Item> = emptyList()
    private val adapter = Rows()
    private var searchHint: CharSequence? = null
    private var searchInput = InputType.TYPE_CLASS_TEXT
    private var searchRows: (String) -> List<Item> = { emptyList() }

    val isShowing: Boolean get() = sheet.isShowing

    fun dismiss() = sheet.dismiss()
    fun onDismiss(action: () -> Unit) = apply { sheet.onDismiss(action) }
    fun button(label: String, closes: Boolean = true, onClick: () -> Unit) = apply { sheet.button(label, closes, onClick) }

    /** Replaces the rows, also while the sheet is open. */
    fun items(rows: List<Item>) = apply {
        items = rows
        adapter.notifyDataSetChanged()
    }

    /** Puts a search box over the list; [rows] gives the rows for what is typed in it. */
    fun search(hint: CharSequence, inputType: Int = InputType.TYPE_CLASS_TEXT, rows: (String) -> List<Item>) = apply {
        searchHint = hint
        searchInput = inputType
        searchRows = rows
        sheet.resizesForKeyboard = true
    }

    fun show() = apply {
        val list = ListView(context).apply {
            divider = null
            selector = RippleDrawable(
                ColorStateList.valueOf(AutoBridgeDesign.tint(AutoBridgeDesign.TEXT, 0.12f)), null, pill(Color.WHITE)
            )
            isDrawSelectorOnTop = true
            clipToPadding = false
            // At the sheet's edge, not over the radio buttons.
            scrollBarStyle = View.SCROLLBARS_OUTSIDE_OVERLAY
            setPadding(context.dp(10), 0, context.dp(10), context.dp(8))
            adapter = this@ListSheet.adapter
            setOnItemClickListener { _, _, at, _ ->
                val item = items.getOrNull(at) ?: return@setOnItemClickListener
                // A second tap while the sheet slides away must not pick again.
                if (!sheet.isShowing) return@setOnItemClickListener
                // Ticking one of many leaves the list open for the next.
                if (item.mark != Mark.MANY) sheet.dismiss()
                item.onClick()
            }
            setOnItemLongClickListener { _, _, at, _ ->
                items.getOrNull(at)?.onRemove?.let { it(); true } ?: false
            }
            // Open on the current choice, with the ones before it in sight.
            val current = items.indexOfFirst { it.mark == Mark.ONE && it.selected }
            if (current > 2) setSelection(current - 2)
        }
        val hint = searchHint
        if (hint == null) {
            sheet.show(list)
            return@apply
        }
        val field = AutoBridgeDesign.searchField(context, hint.toString(), "") { query ->
            items(searchRows(query))
            list.setSelection(0)
        }.apply { inputType = searchInput }
        sheet.show(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(field, LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(context.dp(16), 0, context.dp(16), context.dp(8))
            })
            addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        })
    }

    /** The rounded shape of a pressed or current row: clear of the sheet's edges and its neighbours. */
    private fun pill(fill: Int, stroke: Int = Color.TRANSPARENT) =
        InsetDrawable(AutoBridgeDesign.surface(context, fill, 16, stroke), 0, context.dp(2), 0, context.dp(2))

    private inner class Rows : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View = row(items[position])
    }

    private fun row(item: Item): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(58)
        // A ListView row that holds a focusable child stops answering taps.
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        val current = item.mark == Mark.ONE && item.selected
        if (current) background = pill(
            AutoBridgeDesign.tint(AutoBridgeDesign.ACCENT, 0.14f), AutoBridgeDesign.tint(AutoBridgeDesign.ACCENT, 0.4f)
        )
        // After the background, which brings the inset's own padding.
        val vertical = context.dp(if (item.onRemove != null) 5 else 11)
        setPadding(context.dp(14), vertical, context.dp(if (item.onRemove != null) 6 else 14), vertical)
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                text = item.title
                textSize = 16f
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(
                    when {
                        item.danger -> AutoBridgeDesign.DANGER
                        current -> AutoBridgeDesign.ACCENT
                        else -> AutoBridgeDesign.TEXT
                    }
                )
                if (current) typeface = AppFonts.medium()
            })
            if (item.caption.isNotEmpty()) addView(TextView(context).apply {
                text = item.caption
                textSize = 13f
                setTextColor(AutoBridgeDesign.TEXT_MUTED)
                setPadding(0, context.dp(2), 0, 0)
            })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        when (item.mark) {
            Mark.NONE -> Unit
            Mark.ONE -> addView(ImageView(context).apply {
                setImageResource(if (item.selected) R.drawable.ic_menu_radio_on else R.drawable.ic_menu_radio_off)
                setColorFilter(if (item.selected) AutoBridgeDesign.ACCENT else AutoBridgeDesign.TEXT_MUTED)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(context.dp(24), context.dp(24)).apply { marginStart = context.dp(12) })
            Mark.MANY -> addView(CheckBox(context).apply {
                isChecked = item.selected
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                buttonTintList = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(AutoBridgeDesign.ACCENT, AutoBridgeDesign.TEXT_MUTED)
                )
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = context.dp(8) })
        }
        item.onRemove?.let { remove ->
            addView(BottomSheet.closeIcon(context, context.getString(R.string.action_delete)) { remove() },
                LinearLayout.LayoutParams(context.dp(48), context.dp(48)))
        }
        if (item.mark != Mark.NONE) accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = (if (item.mark == Mark.ONE) RadioButton::class.java else CheckBox::class.java).name
                info.isCheckable = true
                info.isChecked = item.selected
            }
        }
    }

    companion object {
        /** One value out of [options]; the one equal to [current] is marked. */
        fun <T> choose(
            context: Context,
            title: CharSequence,
            options: List<T>,
            current: T?,
            label: (T) -> String,
            caption: (T) -> String = { "" },
            onPick: (T) -> Unit,
        ): ListSheet = ListSheet(context, title).items(options.map { option ->
            Item(label(option), caption(option), Mark.ONE, selected = option == current) { onPick(option) }
        }).show()

        /** Things to do, by name. The one labelled [danger] is drawn as a warning. */
        fun menu(
            context: Context,
            title: CharSequence,
            actions: List<Pair<String, () -> Unit>>,
            danger: String? = null,
        ): ListSheet = ListSheet(context, title).items(actions.map { (label, run) ->
            Item(label, danger = label == danger, onClick = run)
        }).show()
    }
}
