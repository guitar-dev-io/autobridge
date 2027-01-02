package dev.autobridge.library

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import dev.autobridge.R
import dev.autobridge.design.DesignTokens

/**
 * The single home-grid definition, shared by the phone launcher and the Android Auto dashboard.
 *
 * Keeping the order and wording in one place is what makes the two surfaces match: the phone
 * renders every section as a card, and the car renders the same list as grid tiles, paginated to
 * whatever the head unit's grid content limit allows.
 *
 * [webUrl] is set for the sections that are simply a website; everything else is handled by the
 * surface-specific screen for that section.
 */
enum class HomeSection(
    /**
     * Name and second line as string *ids*, resolved per use with [title] and [caption]. An enum
     * constant is built once per process, so text captured here would keep whatever language was
     * in force at class-init and survive a language change unchanged.
     */
    @StringRes val titleRes: Int,
    @StringRes val captionRes: Int,
    private val hue: Int,
    val webUrl: String? = null
) {
    TV(R.string.section_tv, R.string.section_tv_caption, Accents.TV),
    RADIO(R.string.section_radio, R.string.section_radio_caption, Accents.RADIO),
    WEB(R.string.section_web, R.string.section_web_caption, Accents.WEB),
    YOUTUBE(
        R.string.section_youtube, R.string.section_youtube_caption, Accents.VIDEO,
        "https://m.youtube.com"
    ),
    YOUTUBE_MUSIC(
        R.string.section_youtube_music, R.string.section_youtube_music_caption, Accents.VIDEO,
        "https://music.youtube.com"
    ),
    /** , TikTok, Twitch and other web video sites; see [StreamingLinks]. */
    STREAMING(R.string.section_streaming, R.string.section_streaming_caption, Accents.VIDEO),
    /** The map with destination search. Car home card; on the phone it is a Home tile of its own. */
    MAP(R.string.section_map, R.string.section_map_caption, Accents.WEB),
    /** The car's live gauges. Always on the car home; on the phone it is a Home tile of its own. */
    GAUGES(R.string.section_gauges, R.string.section_gauges_caption, Accents.SYSTEM),
    FOLDERS(R.string.section_folders, R.string.section_folders_caption, Accents.FILES),
    FAVORITES(R.string.section_favorites, R.string.section_favorites_caption, Accents.FAVORITE),
    PLAYLISTS(R.string.section_playlists, R.string.section_playlists_caption, Accents.FILES),
    GALLERY(R.string.section_gallery, R.string.section_gallery_caption, Accents.WEB),
    WEATHER(R.string.section_weather, R.string.section_weather_caption, Accents.WEATHER),
    MIRROR(R.string.section_mirror, R.string.section_mirror_caption, Accents.SYSTEM),
    APPS(R.string.section_apps, R.string.section_apps_caption, Accents.SYSTEM),
    REMOTE(R.string.section_remote, R.string.section_remote_caption, Accents.SYSTEM),
    SETTINGS(R.string.section_settings, R.string.section_settings_caption, Accents.SYSTEM);

    /** Its own hue with the Colorful icon style, the theme's accent otherwise. */
    val accent: Int get() = dev.autobridge.design.ThemeHolder.sectionColor(hue)

    /** The section's icon, the same on the phone and on the car. */
    @get:DrawableRes
    val iconRes: Int
        get() = when (this) {
            TV -> R.drawable.ic_tile_tv
            RADIO -> R.drawable.ic_tile_radio
            WEB -> R.drawable.ic_tile_web
            YOUTUBE -> R.drawable.ic_tile_youtube
            YOUTUBE_MUSIC -> R.drawable.ic_tile_youtube_music
            STREAMING -> R.drawable.ic_tile_streaming
            MAP -> R.drawable.ic_menu_map
            GAUGES -> R.drawable.ic_tile_gauge
            FOLDERS -> R.drawable.ic_tile_folder
            FAVORITES -> R.drawable.ic_tile_favorite
            PLAYLISTS -> R.drawable.ic_tile_playlist
            GALLERY -> R.drawable.ic_tile_gallery
            WEATHER -> R.drawable.ic_tile_weather
            MIRROR -> R.drawable.ic_tile_mirror
            APPS -> R.drawable.ic_tile_apps
            REMOTE -> R.drawable.ic_tile_remote
            SETTINGS -> R.drawable.ic_tile_settings
        }

    fun title(context: Context): String = context.getString(titleRes)

    fun caption(context: Context): String = context.getString(captionRes)

    /** The [LibraryActivity] section this tile opens, or null when it is not a library section. */
    val librarySection: LibraryActivity.Section?
        get() = when (this) {
            TV -> LibraryActivity.Section.TV
            RADIO -> LibraryActivity.Section.RADIO
            FOLDERS -> LibraryActivity.Section.FOLDERS
            PLAYLISTS -> LibraryActivity.Section.PLAYLISTS
            GALLERY -> LibraryActivity.Section.GALLERY
            FAVORITES -> LibraryActivity.Section.FAVORITES
            STREAMING -> LibraryActivity.Section.STREAMING
            else -> null
        }

    /**
     * Accent constants mirrored from `AutoBridgeDesign` so this enum stays free of UI imports and
     * can be read by the car screens as well.
     */
    private object Accents {
        const val TV = DesignTokens.Phone.ACCENT_TV
        const val RADIO = DesignTokens.Phone.ACCENT_RADIO
        const val WEB = DesignTokens.Phone.ACCENT_WEB
        const val VIDEO = DesignTokens.Phone.ACCENT_VIDEO
        const val FILES = DesignTokens.Phone.ACCENT_FILES
        const val FAVORITE = DesignTokens.Phone.ACCENT_FAVORITE
        const val SYSTEM = DesignTokens.Phone.ACCENT_SYSTEM
        const val WEATHER = DesignTokens.Phone.WEATHER
    }

    companion object {
        /**
         * Sections the car app offers. `REMOTE` is phone-only: it exists to drive the car screen
         * from the phone, so mirroring it onto the head unit would be circular.
         */
        val carSections: List<HomeSection> = entries.filterNot { it == REMOTE }

        /**
         * Sections the phone home grid offers. `APPS`, `REMOTE` and `SETTINGS` are left out because
         * the phone's bottom navigation already carries all three on every screen — listing them
         * again as tiles gave each destination two identical entry points and pushed the actual
         * content further down the grid. The car keeps them: it has no bottom navigation.
         * `MAP` and `GAUGES` are left out too: phone Home has its own tiles for them.
         */
        val phoneSections: List<HomeSection> =
            entries.filterNot { it == APPS || it == REMOTE || it == SETTINGS || it == MAP || it == GAUGES }
    }
}
