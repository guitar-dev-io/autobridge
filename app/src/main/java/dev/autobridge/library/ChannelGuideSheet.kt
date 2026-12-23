package dev.autobridge.library

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.TextView
import dev.autobridge.R
import dev.autobridge.browser.CappedScrollView
import dev.autobridge.browser.CarMenuList
import dev.autobridge.iptv.IptvEntry
import dev.autobridge.iptv.IptvGuide
import dev.autobridge.iptv.IptvGuideText
import dev.autobridge.iptv.IptvProgramme
import dev.autobridge.iptv.IptvSource
import dev.autobridge.ui.AppFonts
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.dp

/**
 * A channel's whole guide as a sheet from the bottom of the screen: the programme on now, marked,
 * and every listing after it that the loaded guide knows — the full-day view the channel row's
 * one-line now/next cannot give.
 *
 * Opened by a long-press on a live channel tile ([LibraryActivity]). The listings come from the
 * same [IptvGuide] cache the rows read, so a channel already showing a now/next line fills the
 * sheet at once; [IptvGuide.load] is still called for the one channel so a guide not yet fetched
 * (a tile scrolled past before its guide landed) arrives and the sheet redraws when it does.
 */
class ChannelGuideSheet(
    private val context: Context,
    private val source: IptvSource,
    private val entry: IptvEntry,
) {
    private val dialog = Dialog(context)
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(20), context.dp(12), context.dp(20), context.dp(28))
        background = GradientDrawable().apply {
            setColor(SHEET)
            val r = context.dp(28).toFloat()
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
    }

    fun show() {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(CappedScrollView(context).apply { addView(content) })
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        render()
        // Fetch this one channel's guide if it is not loaded yet, and redraw when it lands.
        IptvGuide.load(context, source, listOf(entry)) { if (dialog.isShowing) render() }
        dialog.show()
    }

    private fun render() {
        content.removeAllViews()

        // Grab handle; drag it down to dismiss, like the other sheets.
        val grabHandle = View(context).apply {
            background = AutoBridgeDesign.surface(context, HANDLE, 3, Color.TRANSPARENT)
        }
        content.addView(grabHandle, LinearLayout.LayoutParams(context.dp(40), context.dp(5)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = context.dp(14)
        })

        content.addView(TextView(context).apply {
            text = entry.title
            textSize = 22f
            setTextColor(AutoBridgeDesign.TEXT)
            typeface = AppFonts.bold()
        })
        content.addView(TextView(context).apply {
            text = context.getString(R.string.guide_title)
            textSize = 13f
            setTextColor(MUTED)
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(16) })

        val now = System.currentTimeMillis()
        val schedule = IptvGuide.schedule(source, entry, now)
        if (schedule.isEmpty()) {
            content.addView(TextView(context).apply {
                text = context.getString(R.string.guide_empty)
                textSize = 15f
                setTextColor(MUTED)
                gravity = Gravity.CENTER
                setPadding(0, context.dp(24), 0, context.dp(24))
            })
        } else {
            schedule.forEach { programme -> content.addView(programmeRow(programme, now)) }
        }

        // Rebuilt each render(); re-wire the drag on the fresh handle with the content as the panel.
        CarMenuList.dragToClose(grabHandle, content) { dialog.dismiss() }
    }

    /** One listing: its time span on the left, its title on the right; the one on now is accented. */
    private fun programmeRow(programme: IptvProgramme, nowMs: Long): View {
        val onNow = IptvGuideText.isOnNow(programme, nowMs)
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            background = if (onNow) {
                AutoBridgeDesign.surface(context, AutoBridgeDesign.tint(ACCENT, 0.14f), 12, Color.TRANSPARENT)
            } else {
                null
            }
        }
        row.addView(TextView(context).apply {
            text = IptvGuideText.timeRange(context, programme)
            textSize = 13f
            setTextColor(if (onNow) ACCENT else MUTED)
            typeface = AppFonts.medium()
        }, LinearLayout.LayoutParams(context.dp(108), -2))

        val right = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        right.addView(TextView(context).apply {
            text = programme.title
            textSize = 15f
            setTextColor(AutoBridgeDesign.TEXT)
            typeface = if (onNow) AppFonts.medium() else AppFonts.regular()
        })
        if (onNow) {
            right.addView(TextView(context).apply {
                text = context.getString(R.string.guide_on_now)
                textSize = 12f
                setTextColor(ACCENT)
            })
        } else if (programme.category.isNotBlank()) {
            right.addView(TextView(context).apply {
                text = programme.category
                textSize = 12f
                setTextColor(MUTED)
            })
        }
        row.addView(right, LinearLayout.LayoutParams(0, -2, 1f))

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(row, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private companion object {
        val SHEET: Int get() = MediaTheme.palette.surface
        val HANDLE: Int get() = MediaTheme.palette.hairline
        val ACCENT: Int get() = MediaTheme.palette.accent
        val MUTED: Int get() = MediaTheme.palette.textTertiary
    }
}
