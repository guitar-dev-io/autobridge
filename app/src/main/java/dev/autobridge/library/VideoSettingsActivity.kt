package dev.autobridge.library

import dev.autobridge.R
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import dev.autobridge.i18n.AppLocale
import dev.autobridge.media.PlaybackPositionStore
import dev.autobridge.settings.AspectRatio
import dev.autobridge.settings.ChannelGesture
import dev.autobridge.settings.PlayerDpi
import dev.autobridge.settings.PreferredPlayer
import dev.autobridge.settings.SplitLayout
import dev.autobridge.settings.VideoEngine
import dev.autobridge.settings.VideoSettings
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.dp
import dev.autobridge.ui.AutoBridgeDesign.stack
import dev.autobridge.ui.SettingsUi
import dev.autobridge.ui.AppFonts

/**
 * The Video section of settings: how the phone player decodes, lays out and hands over a picture.
 *
 * Everything here is read by [PlayerActivity] and by
 * [dev.autobridge.media.MediaPlaybackService], and nothing on this screen needs a running player —
 * a value changed while a channel is on air is picked up by the next render or, for the decoder
 * and the enhancement effects, by the service's own listener.
 *
 * Choices open a list rather than cycling on tap: five aspect ratios behind a single row would
 * mean tapping four times to see the fifth, and this is a screen someone reads in a parked car.
 */
class VideoSettingsActivity : Activity() {

    companion object {
        fun intent(context: Context): Intent = Intent(context, VideoSettingsActivity::class.java)
    }

    // Every accent use here is a control or its state (ON badges, values, pills), so it takes
    // the user's accent from Settings > Appearance rather than the video section hue.
    private val accent get() = AutoBridgeDesign.ACCENT

    /** A device without PiP support would show a switch that cannot do anything. */
    private val supportsPip: Boolean
        get() = packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    /** Applies the Settings &gt; Language choice; see [AppLocale.rebase]. */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.autobridge.ui.AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        dev.autobridge.settings.AppearanceStore.refreshPalette(this)
        super.onCreate(savedInstanceState)
        // Status and navigation bar colours and icons follow the page (light pages need dark icons).
        dev.autobridge.settings.ScreenAppearance.applyWindow(this)
        // The page is built in onResume, which also runs on the way back from the enhancement
        // sub-screen; building here too would just throw the first tree away.
    }

    private fun render() {
        val body = AutoBridgeDesign.body(this)

        val playback = ArrayList<View>()
        val picture = ArrayList<View>()

        // The engine choice only exists in a build compiled with -Pautobridge.vlc=true; with the
        // flag off the row is absent and nothing on this screen or in the player exposes VLC.
        if (VideoSettings.isVlcSupported) {
            val engine = VideoSettings.videoEngine(this)
            playback.add(
                choiceRow(getString(R.string.video_engine), R.drawable.ic_browser_settings, getString(engine.labelRes), getString(engine.captionRes)) {
                    choose(getString(R.string.video_engine), VideoEngine.entries, engine, { getString(it.labelRes) }) {
                        VideoSettings.setVideoEngine(this, it)
                    }
                }
            )
        }

        val player = VideoSettings.preferredPlayer(this)
        // Decoder selection is an ExoPlayer concept; under the VLC engine it is inert. The row
        // stays enabled (so it is ready the moment the user switches back to Media3) and swaps its
        // caption, the way the PiP row explains itself rather than vanishing.
        val engineIsVlc = VideoSettings.isVlcSupported &&
            VideoSettings.videoEngine(this) == VideoEngine.VLC
        playback.add(
            choiceRow(
                getString(R.string.video_preferred_player), R.drawable.ic_menu_movie,
                getString(player.labelRes),
                if (engineIsVlc) getString(R.string.video_media3_only) else getString(player.captionRes)
            ) {
                choose(getString(R.string.video_preferred_player), PreferredPlayer.entries, player, { getString(it.labelRes) }) {
                    VideoSettings.setPreferredPlayer(this, it)
                }
            }
        )

        playback.add(
            toggleRow(
                title = getString(R.string.video_background),
                icon = R.drawable.ic_browser_play,
                on = VideoSettings.playInBackground(this),
                onCaption = getString(R.string.video_background_on),
                offCaption = getString(R.string.video_background_off)
            ) {
                VideoSettings.setPlayInBackground(this, !VideoSettings.playInBackground(this))
            }
        )

        playback.add(
            toggleRow(
                title = getString(R.string.video_pip),
                icon = R.drawable.ic_browser_open_external,
                on = supportsPip && VideoSettings.autoPictureInPicture(this),
                onCaption = getString(R.string.video_pip_on),
                offCaption = if (supportsPip) {
                    getString(R.string.video_pip_off)
                } else {
                    getString(R.string.video_pip_unsupported)
                },
                dimmed = !supportsPip
            ) {
                if (!supportsPip) return@toggleRow
                VideoSettings.setAutoPictureInPicture(this, !VideoSettings.autoPictureInPicture(this))
            }
        )

        playback.add(
            toggleRow(
                title = getString(R.string.video_auto_next),
                icon = R.drawable.ic_radio_next,
                on = VideoSettings.autoNextChannel(this),
                onCaption = getString(R.string.video_auto_next_on),
                offCaption = getString(R.string.video_auto_next_off)
            ) {
                VideoSettings.setAutoNextChannel(this, !VideoSettings.autoNextChannel(this))
            }
        )

        playback.add(
            toggleRow(
                title = getString(R.string.video_remember),
                icon = R.drawable.ic_browser_history,
                on = VideoSettings.rememberPosition(this),
                onCaption = getString(R.string.video_remember_on),
                offCaption = getString(R.string.video_remember_off)
            ) {
                val on = !VideoSettings.rememberPosition(this)
                VideoSettings.setRememberPosition(this, on)
                // Off means nothing is kept, not just that nothing is used.
                if (!on) PlaybackPositionStore.clear(this)
            }
        )

        val gesture = VideoSettings.channelGesture(this)
        playback.add(
            choiceRow(getString(R.string.video_change_channel), R.drawable.ic_tile_touch, getString(gesture.labelRes), getString(gesture.captionRes)) {
                choose(getString(R.string.video_change_channel), ChannelGesture.entries, gesture, { getString(it.labelRes) }) {
                    VideoSettings.setChannelGesture(this, it)
                }
            }
        )

        val split = VideoSettings.splitLayout(this)
        picture.add(
            choiceRow(getString(R.string.video_split), R.drawable.ic_browser_split, getString(split.labelRes), getString(split.captionRes)) {
                choose(getString(R.string.video_split), SplitLayout.entries, split, { getString(it.labelRes) }) {
                    VideoSettings.setSplitLayout(this, it)
                }
            }
        )

        val ratio = VideoSettings.aspectRatio(this)
        picture.add(
            choiceRow(getString(R.string.video_ratio), R.drawable.ic_menu_scale, getString(ratio.labelRes), getString(ratio.captionRes)) {
                choose(getString(R.string.video_ratio), AspectRatio.entries, ratio, { getString(it.labelRes) }) {
                    VideoSettings.setAspectRatio(this, it)
                }
            }
        )

        val dpi = VideoSettings.playerDpi(this)
        picture.add(
            choiceRow(getString(R.string.video_dpi), R.drawable.ic_menu_phone, getString(dpi.labelRes), getString(dpi.captionRes)) {
                choose(getString(R.string.video_dpi), PlayerDpi.entries, dpi, { getString(it.labelRes) }) {
                    VideoSettings.setPlayerDpi(this, it)
                }
            }
        )

        val enhancement = VideoSettings.enhancement(this)
        picture.add(
            choiceRow(
                title = getString(R.string.video_enhancement), icon = R.drawable.ic_menu_palette,
                value = getString(if (enhancement.isNeutral) R.string.video_enhancement_open else R.string.media_on),
                caption = if (enhancement.isNeutral) {
                    getString(R.string.video_enhancement_caption)
                } else {
                    getString(
                        R.string.video_enhancement_values,
                        signed(enhancement.brightness), signed(enhancement.contrast), signed(enhancement.saturation)
                    )
                }
            ) {
                startActivity(VideoEnhancementActivity.intent(this))
            }
        )

        val channel = ArrayList<View>()
        channel.add(
            toggleRow(
                title = getString(R.string.video_delay),
                icon = R.drawable.ic_radio_timer,
                on = VideoSettings.showDelay(this),
                onCaption = getString(R.string.video_delay_on),
                offCaption = getString(R.string.video_delay_off)
            ) {
                VideoSettings.setShowDelay(this, !VideoSettings.showDelay(this))
            }
        )

        body.stack(SettingsUi.group(this, getString(R.string.video_group_playback), playback))
        body.stack(SettingsUi.group(this, getString(R.string.video_group_picture), picture))
        body.stack(SettingsUi.group(this, getString(R.string.video_group_channel), channel))

        AutoBridgeDesign.showPage(
            this,
            AutoBridgeDesign.page(
                context = this,
                header = AutoBridgeDesign.header(
                    context = this,
                    title = getString(R.string.video_title),
                    subtitle = getString(R.string.video_subtitle),
                    onBack = { finish() }
                ),
                body = body
            )
        )
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun signed(value: Int): String = if (value > 0) "+$value" else value.toString()

    /**
     * A row that is a switch, in the same shape as the YouTube add-on settings: the badge takes the
     * section accent only while it is on.
     */
    private fun toggleRow(
        title: String,
        icon: Int,
        on: Boolean,
        onCaption: String,
        offCaption: String,
        dimmed: Boolean = false,
        onToggle: () -> Unit
    ): View = SettingsUi.switchRow(
        context = this,
        title = title,
        caption = if (on) onCaption else offCaption,
        icon = icon,
        accent = if (dimmed) AutoBridgeDesign.TEXT_MUTED else accent,
        checked = on
    ) {
        onToggle()
        render()
    }

    private fun choiceRow(title: String, icon: Int, value: String, caption: String, onClick: () -> Unit): View =
        SettingsUi.choiceRow(this, title, value, caption, icon, onClick)

    private fun <T> choose(
        title: String,
        options: List<T>,
        current: T,
        label: (T) -> String,
        onPick: (T) -> Unit
    ) {
        val labels = options.map { option ->
            // The current value is marked rather than only highlighted, so the list says what it
            // is doing now even before anything is picked.
            if (option == current) "● " + label(option) else "   " + label(option)
        }
        AlertDialog.Builder(this, dev.autobridge.settings.ScreenAppearance.dialogTheme())
            .setTitle(title)
            .setItems(labels.toTypedArray()) { _, index ->
                onPick(options[index])
                render()
            }
            .show()
    }
}
