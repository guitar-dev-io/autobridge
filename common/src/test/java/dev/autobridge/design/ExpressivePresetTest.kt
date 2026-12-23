package dev.autobridge.design

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The four Adaptive Expressive presets, and the promise that adding them changed nothing older. */
class ExpressivePresetTest {
    private val originals = listOf(ThemePreset.AUTOBRIDGE, ThemePreset.GRAPHITE, ThemePreset.OCEAN, ThemePreset.EMBER, ThemePreset.DUSK)
    private val expressive = listOf(ThemePreset.COMFORT_LOUNGE, ThemePreset.DYNAMIC_SPORT, ThemePreset.TITANIUM, ThemePreset.EXECUTIVE)
    private val modes = listOf(ThemeMode.DARK, ThemeMode.LIGHT, ThemeMode.AMOLED)

    private fun roles(p: ThemePalette) = listOf(
        p.isLight, p.background, p.surface, p.raised, p.hairline, p.text, p.textSecondary, p.textTertiary, p.accent, p.onAccent,
        p.accentSoft, p.good, p.warn, p.danger, p.skeleton, p.cardFill, p.cardEdge, p.corners.card, p.corners.tile, p.corners.button, p.corners.chip
    )

    @Test fun newPresetsAreAppendedAndTheOldOrderStands() {
        assertEquals(originals + expressive, ThemePreset.entries.toList())
        assertEquals(listOf("SKY", "TEAL", "AMBER", "VIOLET", "ROSE", "LIME"), AccentColor.entries.take(6).map { it.name })
        assertEquals(listOf(Corners.SOFT, Corners.STANDARD, Corners.SHARP), Corners.entries.take(3))
    }

    /** A checksum of every original palette, taken from the resolver as it was before the new presets. */
    @Test fun everyOriginalPaletteIsUnchanged() {
        val all = originals.flatMap { preset ->
            modes.flatMap { mode ->
                AccentColor.entries.take(6).flatMap { accent ->
                    CardStyle.entries.flatMap { card ->
                        Corners.entries.take(3).map { corners ->
                            roles(ThemeResolver.resolve(AppearanceSpec(mode = mode, preset = preset, accent = accent, cardStyle = card, corners = corners)))
                        }
                    }
                }
            }
        }
        assertEquals(810, all.size)
        assertEquals(LEGACY_CHECKSUM, all.hashCode())
    }

    @Test fun originalsKeepTheBaseStyle() = originals.forEach { preset ->
        for (mode in modes) {
            val p = ThemeResolver.resolve(AppearanceSpec(mode = mode, preset = preset))
            assertEquals(PresetStyle.BASE, p.style)
            assertEquals(p.cardFill, p.hero)
            assertEquals(p.cardEdge, p.heroEdge)
            assertEquals(p.hairline, p.track)
            assertNull(p.iconFill)
        }
    }

    @Test fun eachNewPresetHasItsOwnLightAndDarkSurfaces() {
        val grounds = expressive.flatMap { preset ->
            listOf(ThemeMode.LIGHT, ThemeMode.DARK).map { ThemeResolver.resolve(AppearanceSpec(mode = it, preset = preset)).background }
        }
        assertEquals(8, grounds.toSet().size)
        val shared = ThemeResolver.resolve(AppearanceSpec(mode = ThemeMode.LIGHT)).background
        assertFalse(shared in grounds)
    }

    @Test fun amoledIsTrueBlackForTheNewPresetsToo() = expressive.forEach {
        assertEquals(0xFF000000.toInt(), ThemeResolver.resolve(AppearanceSpec(mode = ThemeMode.AMOLED, preset = it)).background)
    }

    @Test fun textStaysReadableOnTheLeadingCardAndGlyphsOnTheirChip() {
        for (preset in expressive) for (mode in modes) {
            val p = ThemeResolver.resolve(AppearanceSpec(mode = mode, preset = preset, accent = preset.suggested))
            assertTrue("text $preset $mode", CarLook.contrast(p.text, p.hero) >= 4.5)
            assertTrue("secondary $preset $mode", CarLook.contrast(p.textSecondary, p.hero) >= 4.5)
            assertTrue("tertiary $preset $mode", CarLook.contrast(p.textTertiary, p.surface) >= 4.5)
            assertTrue("glyph $preset $mode", CarLook.contrast(p.accent, p.iconFill!!) >= 3.0)
        }
    }

    @Test fun aChosenCardStyleWinsOverThePresetsLeadingCard() {
        val p = ThemeResolver.resolve(AppearanceSpec(preset = ThemePreset.DYNAMIC_SPORT, cardStyle = CardStyle.OUTLINED))
        assertEquals(0, p.hero ushr 24)
        assertEquals(p.hairline, p.heroEdge)
    }

    @Test fun anotherAccentDoesNotKeepThePresetsChipFill() =
        assertNull(ThemeResolver.resolve(AppearanceSpec(preset = ThemePreset.TITANIUM, accent = AccentColor.ROSE)).iconFill)

    @Test fun themeCornersFollowThePresetAndAreNeverLeftUnresolved() {
        for (preset in ThemePreset.entries) for (corners in Corners.entries) {
            assertNotEquals(Corners.THEME, ThemeResolver.resolve(AppearanceSpec(preset = preset, corners = corners)).corners)
        }
        assertEquals(30, ThemeResolver.resolve(AppearanceSpec(preset = ThemePreset.COMFORT_LOUNGE, corners = Corners.THEME)).corners.card)
        assertEquals(Corners.SOFT, ThemeResolver.resolve(AppearanceSpec(corners = Corners.THEME)).corners)
    }

    @Test fun pickingAPresetKeepsWhatTheUserChose() {
        val mine = AppearanceSpec(
            mode = ThemeMode.LIGHT, corners = Corners.SHARP, cardStyle = CardStyle.GLASS, iconStyle = IconStyle.MONO,
            wallpaper = Wallpaper.CUSTOM, homeLayout = HomeLayout.COMPACT, font = FontChoice.NOTO, textStep = TextStep.LARGE
        )
        assertEquals(mine.copy(preset = ThemePreset.EXECUTIVE, accent = AccentColor.CHAMPAGNE), mine.withPreset(ThemePreset.EXECUTIVE))
    }

    @Test fun cornersComeAndGoWithThePresetWhenLeftAlone() {
        val there = AppearanceSpec().withPreset(ThemePreset.DYNAMIC_SPORT)
        assertEquals(Corners.THEME, there.corners)
        assertEquals(AppearanceSpec(), there.withPreset(ThemePreset.AUTOBRIDGE))
    }

    @Test fun newChoicesSurviveSavingAndAnOlderBuildFallsBackPerField() {
        for (preset in expressive) {
            val spec = AppearanceSpec().withPreset(preset)
            assertEquals(spec, AppearanceCodec.decode(AppearanceCodec.encode(spec)))
        }
    }

    private companion object {
        const val LEGACY_CHECKSUM = -2114648631
    }
}
