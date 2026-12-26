package dev.autobridge.legacylink

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.webkit.WebView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import androidx.media3.common.Player
import dev.autobridge.R
import dev.autobridge.browser.CrashSafeWebViewClient
import dev.autobridge.car.HomeDashboardLook
import dev.autobridge.core.model.Feature
import dev.autobridge.core.policy.FeaturePolicy
import dev.autobridge.media.MediaPlaybackClient
import dev.autobridge.settings.AppearanceStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch

/**
 * The second pane: a clock with the media controls, or a web page (a web map, say). The web page
 * obeys the same browser policy as the rest of the app.
 */
@SuppressLint("ViewConstructor")
internal class LegacyPanelView(
    context: Context,
    private val config: LegacyLinkConfig,
    private val density: Float,
) : LinearLayout(context) {
    private val playback = MediaPlaybackClient(context)
    private val scope = MainScope()
    private var watch: Job? = null
    private var web: WebView? = null
    private var title: TextView? = null
    private var play: ImageView? = null
    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = refresh()
    }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        if (config.panel == LegacyPanel.WEB && FeaturePolicy().decide(Feature.BROWSER).allowed) buildWeb() else buildMedia()
    }

    private fun dp(value: Int) = (value * density).toInt()

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildWeb() {
        val view = WebView(context)
        view.settings.javaScriptEnabled = true
        view.settings.domStorageEnabled = true
        view.settings.allowFileAccess = false
        view.webViewClient = CrashSafeWebViewClient()
        view.loadUrl(config.panelUrl)
        web = view
        addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun buildMedia() {
        setPadding(dp(16), dp(16), dp(16), dp(16))
        addView(TextClock(context).apply {
            format12Hour = "h:mm"
            format24Hour = "HH:mm"
            gravity = Gravity.CENTER
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 56 * density)
        })
        title = TextView(context).apply {
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 20 * density)
            setPadding(0, dp(8), 0, dp(16))
        }.also { addView(it) }
        val row = LinearLayout(context).apply { gravity = Gravity.CENTER }
        fun button(icon: Int, label: Int, action: () -> Unit) = ImageView(context).apply {
            setImageResource(icon)
            contentDescription = context.getString(label)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            isClickable = true
            setOnClickListener { action() }
            // 64 dp: a finger on a car panel, not on a phone.
            row.addView(this, LayoutParams(dp(64), dp(64)).apply { marginStart = dp(6); marginEnd = dp(6) })
        }
        button(android.R.drawable.ic_media_previous, R.string.legacy_media_previous) { playback.previous() }
        play = button(android.R.drawable.ic_media_play, R.string.legacy_media_play) {
            if (playback.isPlayRequested) playback.pause() else playback.resume()
        }
        button(android.R.drawable.ic_media_next, R.string.legacy_media_next) { playback.next() }
        addView(row)
    }

    fun start() {
        web?.onResume()
        if (web != null) return
        watch?.cancel()
        watch = scope.launch { AppearanceStore.spec.collect { refresh() } }
        if (playback.isConnected) attach() else playback.connect(onConnected = ::attach)
    }

    private fun attach() {
        playback.player?.removeListener(listener)
        playback.player?.addListener(listener)
        refresh()
    }

    /** Colours from the same resolved look as the home, on every change. */
    private fun refresh() {
        val look = HomeDashboardLook.current()
        setBackgroundColor(look.background)
        for (i in 0 until childCount) (getChildAt(i) as? TextView)?.setTextColor(look.textPrimary)
        title?.text = playback.currentTitle ?: context.getString(R.string.legacy_media_nothing)
        play?.setImageResource(
            if (playback.isPlayRequested) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        )
        val row = getChildAt(childCount - 1) as? LinearLayout ?: return
        for (i in 0 until row.childCount) {
            val button = row.getChildAt(i) as ImageView
            button.setColorFilter(look.textPrimary)
            button.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(1), look.textSecondary)
            }
        }
    }

    fun stop() {
        web?.onPause()
        watch?.cancel()
        watch = null
        playback.player?.removeListener(listener)
    }

    fun release() {
        stop()
        web?.let {
            removeView(it)
            it.destroy()
        }
        web = null
        playback.disconnect()
    }
}
