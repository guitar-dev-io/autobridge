package dev.autobridge.car

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import androidx.annotation.DrawableRes
import androidx.car.app.model.CarIcon
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import dev.autobridge.R
import dev.autobridge.design.DesignTokens

/** Square artwork for GridTemplate's 128dp image slot. The host owns its size and touch target. */
internal object DashboardArtwork {
    /** Each kind draws the icon the phone's menus use for the same feature. */
    enum class Kind(@DrawableRes val iconRes: Int) {
        BROWSER(R.drawable.ic_tile_web), MIRROR(R.drawable.ic_tile_mirror),
        MEDIA(R.drawable.ic_browser_play), AGENT(R.drawable.ic_browser_agent),
        QUICK_LAUNCH(R.drawable.ic_tile_apps), RECENT(R.drawable.ic_browser_history),
        MORE(R.drawable.ic_browser_more), YOUTUBE(R.drawable.ic_tile_youtube),
        // Content sections shared with the phone home grid.
        TV(R.drawable.ic_tile_tv), RADIO(R.drawable.ic_tile_radio),
        YOUTUBE_MUSIC(R.drawable.ic_tile_youtube_music), STREAMING(R.drawable.ic_tile_streaming),
        FOLDERS(R.drawable.ic_tile_folder), FAVORITES(R.drawable.ic_tile_favorite),
        PLAYLISTS(R.drawable.ic_tile_playlist), GALLERY(R.drawable.ic_tile_gallery),
        SETTINGS(R.drawable.ic_tile_settings), WEATHER(R.drawable.ic_tile_weather),
        MAP(R.drawable.ic_menu_map), GAUGES(R.drawable.ic_tile_gauge)
    }

    private val icons = mutableMapOf<Pair<Kind, Boolean>, CarIcon>()

    @Synchronized
    fun icon(context: Context, kind: Kind, compact: Boolean = false): CarIcon = icons.getOrPut(kind to compact) {
        // A wide bitmap was scaled into a short thumbnail by DHU, making the glyph tiny.
        // Square transparent art fills the host's 128dp image slot and stays below Binder limits.
        val width = 128
        val height = 128
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        if (compact) {
            val card = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = DesignTokens.DashboardArt.CARD }
            canvas.drawRoundRect(RectF(2f, 2f, 126f, 126f), 12f, 12f, card)
            card.style = Paint.Style.STROKE
            card.strokeWidth = 1.5f
            card.color = DesignTokens.DashboardArt.CARD_EDGE
            canvas.drawRoundRect(RectF(2f, 2f, 126f, 126f), 12f, 12f, card)
        }
        val accent = when (kind) {
            Kind.BROWSER -> DesignTokens.DashboardArt.BROWSER
            Kind.MIRROR -> DesignTokens.DashboardArt.MIRROR
            Kind.MEDIA -> DesignTokens.DashboardArt.MEDIA
            Kind.AGENT -> DesignTokens.DashboardArt.TEAL
            Kind.QUICK_LAUNCH -> DesignTokens.DashboardArt.GREEN
            Kind.TV, Kind.YOUTUBE_MUSIC, Kind.STREAMING -> DesignTokens.DashboardArt.VIDEO
            Kind.RADIO -> DesignTokens.DashboardArt.RADIO
            Kind.FOLDERS, Kind.PLAYLISTS, Kind.GAUGES -> DesignTokens.DashboardArt.GREEN
            Kind.FAVORITES -> DesignTokens.DashboardArt.FAVORITES
            Kind.GALLERY, Kind.MAP -> DesignTokens.DashboardArt.TEAL
            Kind.RECENT, Kind.MORE, Kind.YOUTUBE, Kind.SETTINGS -> DesignTokens.DashboardArt.NEUTRAL
            Kind.WEATHER -> DesignTokens.DashboardArt.WEATHER
        }
        val side = if (compact) 72 else 104
        ContextCompat.getDrawable(context, kind.iconRes)?.mutate()?.run {
            setTint(if (compact) DesignTokens.DashboardArt.GLYPH_COMPACT else accent)
            setBounds((width - side) / 2, (height - side) / 2, (width + side) / 2, (height + side) / 2)
            draw(canvas)
        }
        CarIcon.Builder(IconCompat.createWithBitmap(bitmap)).build()
    }
}
