package dev.autobridge.library

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.browser.CappedScrollView
import dev.autobridge.browser.CarMenuList
import dev.autobridge.radio.RadioSong
import dev.autobridge.radio.RadioSongStore
import dev.autobridge.ui.AppFonts
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.dp

/**
 * The songs radio stations have named while they played, newest first, as a sheet from the bottom
 * of the screen — the answer to "what was that song?" after it has finished.
 *
 * Opened from the radio player's header ([RadioPlayerActivity]). The list is what
 * [RadioSongStore] kept from each stream's ICY title, so it redraws while open when a new song
 * starts. Tapping a song copies "Artist – Song" to search for it elsewhere.
 */
class RadioSongsSheet(private val context: Context) {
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
    private val onChanged: () -> Unit = { if (dialog.isShowing) render() }

    fun show() {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(CappedScrollView(context).apply { addView(content) })
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        render()
        RadioSongStore.addListener(onChanged)
        dialog.setOnDismissListener { RadioSongStore.removeListener(onChanged) }
        dialog.show()
    }

    private fun render() {
        content.removeAllViews()
        val songs = RadioSongStore.songs(context)

        val grabHandle = View(context).apply {
            background = AutoBridgeDesign.surface(context, HANDLE, 3, Color.TRANSPARENT)
        }
        content.addView(grabHandle, LinearLayout.LayoutParams(context.dp(40), context.dp(5)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = context.dp(14)
        })

        // Title on the left, "Clear" on the right once there is something to clear.
        val titleRow = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        titleRow.addView(TextView(context).apply {
            text = context.getString(R.string.radio_songs_title)
            textSize = 22f
            setTextColor(AutoBridgeDesign.TEXT)
            typeface = AppFonts.bold()
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (songs.isNotEmpty()) {
            titleRow.addView(TextView(context).apply {
                text = context.getString(R.string.radio_songs_clear)
                textSize = 14f
                setTextColor(ACCENT)
                typeface = AppFonts.medium()
                setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
                isClickable = true
                isFocusable = true
                setOnClickListener { RadioSongStore.clear(context) }
            })
        }
        content.addView(titleRow)
        content.addView(TextView(context).apply {
            text = context.getString(R.string.radio_songs_caption)
            textSize = 13f
            setTextColor(MUTED)
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(16) })

        if (songs.isEmpty()) {
            content.addView(TextView(context).apply {
                text = context.getString(R.string.radio_songs_empty)
                textSize = 15f
                setTextColor(MUTED)
                gravity = Gravity.CENTER
                setPadding(0, context.dp(24), 0, context.dp(24))
            })
        } else {
            songs.forEach { content.addView(songRow(it)) }
        }

        CarMenuList.dragToClose(grabHandle, content) { dialog.dismiss() }
    }

    /** The song, who sang it and where it played, and when — today's songs show only the time. */
    private fun songRow(song: RadioSong): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener { copy(song) }
        }
        val left = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        left.addView(TextView(context).apply {
            text = song.song
            textSize = 15f
            setTextColor(AutoBridgeDesign.TEXT)
            typeface = AppFonts.medium()
        })
        val detail = listOfNotNull(song.artist, song.station.takeIf { it.isNotBlank() }).joinToString(" · ")
        if (detail.isNotBlank()) {
            left.addView(TextView(context).apply {
                text = detail
                textSize = 12f
                setTextColor(MUTED)
            })
        }
        row.addView(left, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(TextView(context).apply {
            text = heardAt(song.heardAtMs)
            textSize = 12f
            setTextColor(MUTED)
            gravity = Gravity.END
        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = context.dp(12) })
        return row
    }

    private fun heardAt(atMs: Long): String {
        val flags = if (DateUtils.isToday(atMs)) DateUtils.FORMAT_SHOW_TIME
        else DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_SHOW_TIME
        return DateUtils.formatDateTime(context, atMs, flags)
    }

    private fun copy(song: RadioSong) {
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(song.display, song.display))
        Toast.makeText(context, context.getString(R.string.radio_songs_copied, song.display), Toast.LENGTH_SHORT).show()
    }

    private companion object {
        val SHEET: Int get() = MediaTheme.palette.surface
        val HANDLE: Int get() = MediaTheme.palette.hairline
        val ACCENT: Int get() = MediaTheme.palette.accent
        val MUTED: Int get() = MediaTheme.palette.textTertiary
    }
}
