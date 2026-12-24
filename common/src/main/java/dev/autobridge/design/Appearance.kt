package dev.autobridge.design

/**
 * The user's Appearance choices (Settings > Appearance), as plain data.
 *
 * Pure Kotlin so the resolver and the codec are unit-tested without a device. The store that
 * persists it lives in :app (`dev.autobridge.settings.AppearanceStore`); [ThemeResolver] turns it
 * into the [ThemePalette] every surface paints with. Defaults are the "AutoBridge" look from the
 * redesign: dark, Sky accent, Dashboard home, Glow wallpaper.
 */
data class AppearanceSpec(
    val mode: ThemeMode = ThemeMode.DARK,
    val preset: ThemePreset = ThemePreset.AUTOBRIDGE,
    val accent: AccentColor = AccentColor.SKY,
    val font: FontChoice = FontChoice.INTER,
    /** The Thai letterforms, whichever [font] draws the Latin. */
    val thai: ThaiStyle = ThaiStyle.SYSTEM,
    val textStep: TextStep = TextStep.DEFAULT,
    /** Use Android's own font size instead of [textStep]. */
    val followSystemText: Boolean = false,
    val homeLayout: HomeLayout = HomeLayout.DASHBOARD,
    /** The wallpaper for the dark themes, and for the light ones too unless [lightWallpaper] is set. */
    val wallpaper: Wallpaper = Wallpaper.GLOW,
    val wallpaperTarget: WallpaperTarget = WallpaperTarget.BOTH,
    /** 0..70, the share of black (white in light mode) laid over the wallpaper. */
    val wallpaperDim: Int = 20,
    /** 0..[WallpaperCatalog.MAX_BLUR]: how soft an image or photo is drawn. */
    val wallpaperBlur: Int = 0,
    /** Degrees, 0..360 in steps of 15, for the gradients that turn. */
    val wallpaperAngle: Int = WallpaperCatalog.DEFAULT_ANGLE,
    /** Which part of an image or photo each screen shows. */
    val phoneCrop: WallpaperCrop = WallpaperCrop.FULL,
    val carCrop: WallpaperCrop = WallpaperCrop.FULL,
    /** The light themes' own wallpaper; null keeps one wallpaper for light and dark. */
    val lightWallpaper: WallpaperLook? = null,
    val blurBehindCards: Boolean = true,
    val iconStyle: IconStyle = IconStyle.TINTED,
    val cardStyle: CardStyle = CardStyle.ELEVATED,
    val corners: Corners = Corners.SOFT,
    val showTileLabels: Boolean = true,
    /** Android Auto uses this look too; off keeps the car on [AppearanceSpec] defaults. */
    val carSameLook: Boolean = true,
    /** CPU, memory and temperature in the car home's header. */
    val carSystemStatus: Boolean = true,
    /** [ThemeMode.AUTO]: dark from this minute of the day... */
    val autoDarkFrom: Int = 18 * 60 + 30,
    /** ...until this one. */
    val autoDarkTo: Int = 6 * 60 + 30
) {
    /** The wallpaper settings of the dark themes (and of both when there is no [lightWallpaper]). */
    val darkLook: WallpaperLook
        get() = WallpaperLook(wallpaper, wallpaperDim, wallpaperBlur, wallpaperAngle, phoneCrop, carCrop)

    val separateWallpapers: Boolean get() = lightWallpaper != null

    /** The wallpaper that applies on a [light] or dark theme. */
    fun wallpaperLook(light: Boolean): WallpaperLook = if (light) lightWallpaper ?: darkLook else darkLook

    /** [look] stored for a light or dark theme: the light slot only when the wallpapers are separate. */
    fun withWallpaperLook(light: Boolean, look: WallpaperLook): AppearanceSpec =
        if (light && lightWallpaper != null) copy(lightWallpaper = look) else copy(
            wallpaper = look.wallpaper,
            wallpaperDim = look.dim,
            wallpaperBlur = look.blur,
            wallpaperAngle = look.angle,
            phoneCrop = look.phoneCrop,
            carCrop = look.carCrop
        )

    /**
     * Turns separate light and dark wallpapers [on] or off. On, both start from what is showing.
     * Off, the one that was being edited ([editingLight]) is kept for both.
     */
    fun withSeparateWallpapers(on: Boolean, editingLight: Boolean): AppearanceSpec = when {
        on == separateWallpapers -> this
        on -> copy(lightWallpaper = darkLook)
        else -> (if (editingLight) copy(lightWallpaper = null).withWallpaperLook(false, lightWallpaper ?: darkLook) else copy(lightWallpaper = null))
    }

    /**
     * [preset] picked: its suggested accent comes with it, as it always has, and its corners do
     * too unless the user chose other ones. Mode, icons, cards, wallpaper, layout and fonts stay.
     */
    fun withPreset(preset: ThemePreset): AppearanceSpec = copy(
        preset = preset,
        accent = preset.suggested,
        corners = if (corners == this.preset.suggestedCorners) preset.suggestedCorners else corners
    )

    companion object {
        val DEFAULT = AppearanceSpec()
        const val MAX_DIM = 70
    }
}

enum class ThemeMode { SYSTEM, LIGHT, DARK, AMOLED, AUTO }

/**
 * Theme families. A preset also suggests an accent ([suggested]) and corner radii ([ownCorners]).
 *
 * The first five are dark surface families: light mode uses one shared set. The Adaptive
 * Expressive four after them carry a full scheme for light ([light]) and for dark ([dark]).
 * Stored by name, so new ones go at the end and none is renamed.
 */
enum class ThemePreset(
    val background: Int,
    val surface: Int,
    val raised: Int,
    val hairline: Int,
    val suggested: AccentColor,
    val light: PresetScheme? = null,
    val dark: PresetScheme? = null,
    val style: PresetStyle = PresetStyle.BASE,
    /** What [Corners.THEME] means under this preset. */
    val ownCorners: Corners = Corners.SOFT,
    /** The brightness the preset was designed around. A hint for the picker; never applied. */
    val suitsLight: Boolean = false
) {
    AUTOBRIDGE(0xFF10141B.toInt(), 0xFF1A202B.toInt(), 0xFF222A37.toInt(), 0xFF2B3443.toInt(), AccentColor.SKY),
    GRAPHITE(0xFF121316.toInt(), 0xFF1C1D21.toInt(), 0xFF25272C.toInt(), 0xFF33353B.toInt(), AccentColor.TEAL),
    OCEAN(0xFF0C161B.toInt(), 0xFF152229.toInt(), 0xFF1C2C34.toInt(), 0xFF263A44.toInt(), AccentColor.TEAL),
    EMBER(0xFF14110E.toInt(), 0xFF201B17.toInt(), 0xFF2A231D.toInt(), 0xFF3A3027.toInt(), AccentColor.AMBER),
    DUSK(0xFF12111A.toInt(), 0xFF1C1B28.toInt(), 0xFF252333.toInt(), 0xFF322F44.toInt(), AccentColor.VIOLET),
    COMFORT_LOUNGE(
        0xFF19231A.toInt(), 0xFF253125.toInt(), 0xFF303D2E.toInt(), 0xFF53654B.toInt(), AccentColor.SAGE,
        light = PresetScheme(
            background = 0xFFF8F5E9, surface = 0xFFF0F1DC, raised = 0xFFE5EBD6, iconFill = 0xFFD9E5C8, text = 0xFF112516,
            textSecondary = 0xFF526245, textTertiary = 0xFF5F6C4C, hairline = 0xFFC1CCB0, track = 0xFFCFDBBC, hero = 0xFFE9EDD8
        ),
        dark = PresetScheme(
            background = 0xFF19231A, surface = 0xFF253125, raised = 0xFF303D2E, iconFill = 0xFF3D4E36, text = 0xFFF4F6EC,
            textSecondary = 0xFFBAC8B2, textTertiary = 0xFFA7B4A0, hairline = 0xFF53654B, track = 0xFF3A4C35, hero = 0xFF263923
        ),
        style = PresetStyle(arcScale = 1.15f, motionMs = 240),
        ownCorners = Corners.ROUND,
        suitsLight = true
    ),
    DYNAMIC_SPORT(
        0xFF16191E.toInt(), 0xFF21262D.toInt(), 0xFF2A3039.toInt(), 0xFF46515F.toInt(), AccentColor.CRIMSON,
        light = PresetScheme(
            background = 0xFFF5F4F4, surface = 0xFFFFFFFF, raised = 0xFFE9E6E9, iconFill = 0xFFE8D9DC, text = 0xFF242029,
            textSecondary = 0xFF5D535A, textTertiary = 0xFF6D646A, hairline = 0xFFC9BFC5, track = 0xFFDFD8DC, hero = 0xFFF0E5E6
        ),
        dark = PresetScheme(
            background = 0xFF16191E, surface = 0xFF21262D, raised = 0xFF2A3039, iconFill = 0xFF333944, text = 0xFFF7F8FB,
            textSecondary = 0xFFB7C1CB, textTertiary = 0xFFA4ADB6, hairline = 0xFF46515F, track = 0xFF353E48, hero = 0xFF20262E
        ),
        style = PresetStyle(
            edgedCards = true, outlinedChips = true, cornerAccent = true, arcScale = 0.72f, buttArc = true, arcTicks = true, motionMs = 150
        ),
        ownCorners = Corners.ANGULAR,
        suitsLight = false
    ),
    TITANIUM(
        0xFF16212C.toInt(), 0xFF202F3C.toInt(), 0xFF293E4E.toInt(), 0xFF435A70.toInt(), AccentColor.STEEL,
        light = PresetScheme(
            background = 0xFFE8EDF4, surface = 0xFFF6F8FC, raised = 0xFFDDE7F2, iconFill = 0xFFD3E2F3, text = 0xFF182C40,
            textSecondary = 0xFF496177, textTertiary = 0xFF52697D, hairline = 0xFFB5C7DA, track = 0xFFC8D7E5, hero = 0xFFDCE7F1
        ),
        dark = PresetScheme(
            background = 0xFF16212C, surface = 0xFF202F3C, raised = 0xFF293E4E, iconFill = 0xFF314A61, text = 0xFFF3F7FB,
            textSecondary = 0xFFB0C4D7, textTertiary = 0xFF9EB0C2, hairline = 0xFF435A70, track = 0xFF344B62, hero = 0xFF24394B
        ),
        style = PresetStyle(edgedCards = true, outlinedChips = true, arcScale = 0.86f, motionMs = 180),
        ownCorners = Corners.STANDARD,
        suitsLight = true
    ),
    EXECUTIVE(
        0xFF251F1B.toInt(), 0xFF382E27.toInt(), 0xFF493B31.toInt(), 0xFF6A5846.toInt(), AccentColor.CHAMPAGNE,
        light = PresetScheme(
            background = 0xFFF6EFE4, surface = 0xFFFFFAF2, raised = 0xFFEBDFD1, iconFill = 0xFFE5D2B9, text = 0xFF2D241B,
            textSecondary = 0xFF655948, textTertiary = 0xFF6C6151, hairline = 0xFFCAB7A0, track = 0xFFDFD0BF, hero = 0xFFF0E3D2
        ),
        dark = PresetScheme(
            background = 0xFF251F1B, surface = 0xFF382E27, raised = 0xFF493B31, iconFill = 0xFF504232, text = 0xFFF6EFE4,
            textSecondary = 0xFFD1C1AE, textTertiary = 0xFFBCAE9C, hairline = 0xFF6A5846, track = 0xFF4B4034, hero = 0xFF33291F
        ),
        style = PresetStyle(edgedCards = true, outlinedChips = true, arcScale = 0.64f, motionMs = 220),
        ownCorners = Corners.REFINED,
        suitsLight = false
    );

    /** The scheme for a [light] or dark theme, or null for the original presets. */
    fun scheme(light: Boolean): PresetScheme? = if (light) this.light else dark

    /** One of the four Adaptive Expressive presets. */
    val expressive: Boolean get() = dark != null

    /** The corner choice that goes with the preset: its own, or the original soft one. */
    val suggestedCorners: Corners get() = if (expressive) Corners.THEME else Corners.SOFT
}

/** The one saturated colour on a screen. [onDark] for dark and AMOLED, [onLight] for light. */
enum class AccentColor(val onDark: Int, val onLight: Int) {
    SKY(0xFF67A9FF.toInt(), 0xFF1F67C7.toInt()),
    TEAL(0xFF5FD0C4.toInt(), 0xFF0B7A70.toInt()),
    AMBER(0xFFFFB35C.toInt(), 0xFF955800.toInt()),
    VIOLET(0xFFA99BF2.toInt(), 0xFF5A46C8.toInt()),
    ROSE(0xFFFF8FA3.toInt(), 0xFFB02E4A.toInt()),
    LIME(0xFF9BE08A.toInt(), 0xFF3B7629.toInt()),
    SAGE(0xFFA9C78F.toInt(), 0xFF4B663A.toInt()),
    CRIMSON(0xFFFF6169.toInt(), 0xFFB92734.toInt()),
    STEEL(0xFF8FBCE8.toInt(), 0xFF245A8D.toInt()),
    CHAMPAGNE(0xFFCEAB7A.toInt(), 0xFF7D5A2B.toInt())
}

enum class FontChoice { INTER, MANROPE, IBM_PLEX, NOTO, SYSTEM }

/**
 * Which Thai letterforms the app draws. Inter, Manrope and Plex have no Thai, so without a choice
 * the phone's own Thai font fills in. [LOOPED] has the traditional head loops (easier to read in
 * running text), [LOOPLESS] is the modern open form (cleaner at a glance, as on a head unit).
 */
enum class ThaiStyle { SYSTEM, LOOPED, LOOPLESS }

/** Manual text size steps. [scale] is the Android fontScale it stands for. */
enum class TextStep(val scale: Float) {
    SMALL(0.85f), DEFAULT(1f), LARGE(1.15f), LARGER(1.3f), HUGE(1.5f), MAX(2f)
}

enum class HomeLayout { CLASSIC, DASHBOARD, COMPACT }

/** What a wallpaper is made of, which decides the tab it sits in and what can be adjusted. */
enum class WallpaperKind { SOLID, GRADIENT, IMAGE, PHOTO }

/**
 * Every wallpaper AutoBridge can draw behind its own screens. The first six are the original
 * choices and keep their names, since the choice is stored by name; [SOLID] is the Slate tint.
 * Images are drawn in code, so they ship without files and stay sharp at any size.
 */
enum class Wallpaper(val kind: WallpaperKind) {
    NONE(WallpaperKind.SOLID), GLOW(WallpaperKind.GRADIENT), LINES(WallpaperKind.SOLID),
    NIGHT_ROAD(WallpaperKind.GRADIENT), SOLID(WallpaperKind.SOLID), CUSTOM(WallpaperKind.PHOTO),
    SOLID_NAVY(WallpaperKind.SOLID), SOLID_FOREST(WallpaperKind.SOLID), SOLID_PLUM(WallpaperKind.SOLID),
    SOLID_WINE(WallpaperKind.SOLID), SOLID_EMBER(WallpaperKind.SOLID),
    GRADIENT_AURORA(WallpaperKind.GRADIENT), GRADIENT_SUNSET(WallpaperKind.GRADIENT), GRADIENT_OCEAN(WallpaperKind.GRADIENT),
    GRADIENT_EMBER(WallpaperKind.GRADIENT), GRADIENT_VIOLET(WallpaperKind.GRADIENT), GRADIENT_MINT(WallpaperKind.GRADIENT),
    IMAGE_MIDNIGHT_ROAD(WallpaperKind.IMAGE), IMAGE_BLUE_HOUR(WallpaperKind.IMAGE), IMAGE_AMBER_DUSK(WallpaperKind.IMAGE),
    IMAGE_AURORA(WallpaperKind.IMAGE), IMAGE_CITY_LIGHTS(WallpaperKind.IMAGE), IMAGE_CALM_SEA(WallpaperKind.IMAGE),
    IMAGE_DUNES(WallpaperKind.IMAGE), IMAGE_MORNING_MIST(WallpaperKind.IMAGE)
}

enum class WallpaperTarget { PHONE, CAR, BOTH }

/**
 * How menu icons are coloured. [TINTED], the default, draws every icon in the theme's accent on a
 * soft fill of it; [COLORFUL] gives each section its own hue; [ACCENT] fills the chip with the
 * accent; [MONO] uses the raised surface and text colours.
 */
enum class IconStyle { TINTED, COLORFUL, ACCENT, MONO }

enum class CardStyle { ELEVATED, OUTLINED, GLASS }

/**
 * Corner radii in dp. The user picks one of [choices]; the rest are what [THEME] stands for under
 * a preset that brings its own ([ThemePreset.ownCorners]). A palette never carries [THEME].
 */
enum class Corners(val card: Int, val tile: Int, val button: Int, val chip: Int) {
    SOFT(22, 20, 14, 14),
    STANDARD(16, 14, 12, 12),
    SHARP(8, 8, 8, 6),
    /** Whatever the preset asks for. The radii here are never drawn: see [resolved]. */
    THEME(22, 20, 14, 14),
    ROUND(30, 26, 26, 26),
    ANGULAR(12, 11, 10, 10),
    REFINED(20, 18, 16, 15);

    /** The radii to draw with under [preset]. */
    fun resolved(preset: ThemePreset): Corners = if (this == THEME) preset.ownCorners else this

    companion object {
        /** What Settings > Appearance offers, in order. */
        val choices: List<Corners> = listOf(THEME, SOFT, STANDARD, SHARP)
    }
}
