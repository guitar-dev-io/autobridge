package dev.autobridge.legacylink

import dev.autobridge.display.RearDisplays.Facts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyDisplayTest {
    private fun display(id: Int, name: String = "HDMI $id", presentation: Boolean = true, private: Boolean = false, valid: Boolean = true) =
        Facts(id, name, presentation, private, valid, isOn = true)

    private fun status(vararg displays: Facts, enabled: Boolean = true, mode: ConnectionMode = ConnectionMode.LEGACY_HDMI, preferred: String? = null, shownOn: Int? = null) =
        LegacyLinkRules.status(enabled, mode, displays.toList(), preferred, shownOn)

    @Test fun offWhenDisabledOrAndroidAuto() {
        assertEquals(LinkStatus.Off, status(display(2), enabled = false))
        assertEquals(LinkStatus.Off, status(display(2), mode = ConnectionMode.ANDROID_AUTO))
    }

    @Test fun connectAndDisconnect() {
        assertEquals(LinkStatus.NoDisplay, status())
        assertEquals(LinkStatus.Detected(2, "HDMI 2"), status(display(2)))
        assertEquals(LinkStatus.Connected(2, "HDMI 2"), status(display(2), shownOn = 2))
        // Unplugged while shown: never stays "connected".
        assertEquals(LinkStatus.NoDisplay, status(shownOn = 2))
    }

    @Test fun unusableDisplaysSayWhy() {
        assertEquals(LinkStatus.Unsupported(UnsupportedReason.PRIVATE_DISPLAY), status(display(2, private = true)))
        assertEquals(LinkStatus.Unsupported(UnsupportedReason.NOT_A_PRESENTATION_DISPLAY), status(display(2, presentation = false)))
        assertEquals(LinkStatus.Unsupported(UnsupportedReason.INVALID), status(display(2, valid = false)))
    }

    @Test fun ownVirtualDisplaysAndThePhoneAreNotCarScreens() {
        assertEquals(LinkStatus.NoDisplay, status(display(5, name = "AutoBridge Duo", private = true), display(0)))
    }

    @Test fun preferredDisplayWinsWhileItIsThere() {
        val two = listOf(display(2, "A"), display(3, "B"))
        assertEquals(3, LegacyLinkRules.select(two, "B")?.id)
        assertEquals(2, LegacyLinkRules.select(two, "gone")?.id)
    }

    @Test fun profileSizeAppliesOnlyWhenNoResolutionIsChosen() {
        assertNull(LegacyLinkConfig().requestedSize)
        assertEquals(LegacySize(800, 480), LegacyLinkConfig(profile = LegacyDisplayProfile.HONDA_LEGACY).requestedSize)
        assertEquals(
            LegacySize(1024, 600),
            LegacyLinkConfig(profile = LegacyDisplayProfile.HONDA_LEGACY, resolution = LegacySize(1024, 600)).requestedSize,
        )
    }

    @Test fun noProfileClaimsVerifiedHardware() {
        assertTrue(LegacyDisplayProfile.entries.none { it.verified })
        assertTrue(LegacyDisplayProfile.HONDA_LEGACY.experimental)
    }

    @Test fun sizeParsing() {
        assertEquals(LegacySize(800, 480), LegacySize.parse("800 × 480"))
        assertNull(LegacySize.parse("80x48"))
        assertNull(LegacySize.parse("800"))
        assertNull(LegacySize.parse("axb"))
    }

    @Test fun fitLetterboxesAndRoundTrips() {
        val v = LegacyViewport.of(LegacySize(1920, 1080), LegacySize(800, 480), LegacyScaling.FIT)
        assertEquals(2.25f, v.scaleX, 0.001f)
        assertEquals(60f, v.left, 0.001f)
        assertEquals(0f, v.top, 0.001f)
        val (x, y) = v.toOutput(400f, 240f)
        assertEquals(960f, x, 0.001f)
        assertEquals(540f, y, 0.001f)
        assertEquals(400f, v.toLogical(x, y).first, 0.001f)
    }

    @Test fun fillCropsAndStretchDistorts() {
        val fill = LegacyViewport.of(LegacySize(1920, 1080), LegacySize(800, 480), LegacyScaling.FILL)
        assertEquals(2.4f, fill.scaleX, 0.001f)
        assertTrue(fill.top < 0)
        val stretch = LegacyViewport.of(LegacySize(1920, 1080), LegacySize(800, 480), LegacyScaling.STRETCH)
        assertEquals(2.4f, stretch.scaleX, 0.001f)
        assertEquals(2.25f, stretch.scaleY, 0.001f)
    }

    @Test fun automaticResolutionFollowsTheDisplayAsItChanges() {
        val before = LegacyViewport.of(LegacySize(1280, 720), null, LegacyScaling.FIT)
        val after = LegacyViewport.of(LegacySize(720, 1280), null, LegacyScaling.FIT)
        assertEquals(LegacySize(1280, 720), before.logical)
        assertEquals(LegacySize(720, 1280), after.logical)
        assertEquals(1f, after.scaleX, 0f)
    }

    @Test fun densityAndOverscan() {
        assertEquals(140, LegacyViewport.autoDensityDpi(LegacySize(800, 480)))
        assertEquals(160, LegacyViewport.autoDensityDpi(LegacySize(1024, 600)))
        assertEquals(288, LegacyViewport.autoDensityDpi(LegacySize(1920, 1080)))
        assertEquals(40 to 24, LegacyViewport.overscanInsets(LegacySize(800, 480), 5))
        assertEquals(80 to 48, LegacyViewport.overscanInsets(LegacySize(800, 480), 50))
    }

    @Test fun panesCoverTheAreaWithoutOverlap() {
        val area = PaneRect(10, 20, 1000, 500)
        assertEquals(area to null, LegacyPaneLayout.FULL.split(area, 8))
        for (layout in LegacyPaneLayout.entries - LegacyPaneLayout.FULL) {
            val (main, side) = layout.split(area, 8)
            side!!
            if (layout.stacked) {
                assertEquals(main.bottom + 8, side.top)
                assertEquals(area.bottom, side.bottom)
                assertEquals((500 - 8) * layout.mainPercent / 100, main.height)
            } else {
                assertEquals(main.right + 8, side.left)
                assertEquals(area.right, side.right)
                assertEquals((1000 - 8) * layout.mainPercent / 100, main.width)
            }
        }
    }

    @Test
    fun everyOfferedSplitExists() {
        LegacyPaneLayout.SHARES.forEach { share ->
            listOf(true, false).forEach { stacked ->
                val panes = LegacyPaneLayout.of(stacked, share)
                assertEquals(share, panes.mainPercent)
                assertEquals(stacked, panes.stacked)
            }
        }
        assertEquals(LegacyPaneLayout.entries.toSet() - LegacyPaneLayout.FULL,
            LegacyPaneLayout.SHARES.flatMap { listOf(LegacyPaneLayout.of(true, it), LegacyPaneLayout.of(false, it)) }.toSet())
    }
}
