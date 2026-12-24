package dev.autobridge.boxmode

import dev.autobridge.boxmode.input.BoxTouchRouter
import dev.autobridge.boxmode.input.CarTouch
import dev.autobridge.boxmode.input.PaneTouch
import dev.autobridge.boxmode.input.TouchAction
import dev.autobridge.boxmode.input.TouchAction.CANCEL
import dev.autobridge.boxmode.input.TouchAction.DOWN
import dev.autobridge.boxmode.input.TouchAction.MOVE
import dev.autobridge.boxmode.input.TouchAction.UP
import dev.autobridge.boxmode.input.TouchPoint
import dev.autobridge.boxmode.layout.BoxLayout
import dev.autobridge.boxmode.layout.BoxPreset
import dev.autobridge.boxmode.layout.BoxScreen
import dev.autobridge.boxmode.safety.BoxSafetyGate
import dev.autobridge.boxmode.safety.VehicleSignals
import dev.autobridge.boxmode.session.EndReason
import dev.autobridge.boxmode.session.ReconnectPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LayoutTest {
    private val hd = BoxScreen(1280, 720, 160)
    private fun BoxLayout.widths() = order.mapNotNull { panes.pane(it)?.rect?.width }

    @Test fun `presets tile the screen`() {
        assertEquals(listOf(640, 640), BoxLayout(hd, listOf(1, 2, 3), BoxPreset.DUO_50_50).widths())
        assertEquals(listOf(896, 384), BoxLayout(hd, listOf(1, 2, 3), BoxPreset.DUO_70_30).widths())
        assertEquals(listOf(384, 896), BoxLayout(hd, listOf(1, 2, 3), BoxPreset.DUO_30_70).widths())
        for (preset in BoxPreset.entries) for (screen in listOf(hd, BoxScreen(801, 479, 120), BoxScreen(1080, 1920, 200))) {
            val layout = BoxLayout(screen, listOf(1, 2, 3), preset)
            val rects = layout.order.mapNotNull { layout.panes.pane(it)?.rect }
            assertEquals("$preset $screen", screen.width * screen.height, rects.sumOf { it.width * it.height })
        }
    }

    @Test fun `portrait stacks`() {
        val layout = BoxLayout(BoxScreen(720, 1280, 160), listOf(1, 2), BoxPreset.DUO_50_50)
        assertEquals(listOf(720, 720), layout.widths())
        assertEquals(640, layout.panes.pane(2)!!.rect.top)
    }

    @Test fun `too small a screen falls back to a simpler preset`() {
        val small = BoxScreen(800, 480, 240) // 533 x 320 dp
        assertEquals(BoxPreset.DUO_50_50, BoxLayout(small, listOf(1, 2, 3), BoxPreset.DUO_70_30).effectivePreset)
        assertEquals(BoxPreset.SINGLE, BoxLayout(BoxScreen(800, 480, 400), listOf(1, 2), BoxPreset.DUO_50_50).effectivePreset)
        // The choice is kept, so a bigger car gets it back.
        assertEquals(BoxPreset.DUO_70_30, BoxLayout(small, listOf(1, 2), BoxPreset.DUO_70_30).on(hd).effectivePreset)
    }

    @Test fun `swap and fullscreen`() {
        val layout = BoxLayout(hd, listOf(1, 2, 3), BoxPreset.DUO_70_30)
        assertEquals(listOf(2, 1, 3), layout.swapped().order)
        val full = layout.toggleFullscreen(2)
        assertNull(full.panes.pane(1))
        assertEquals(1280, full.panes.pane(2)!!.rect.width)
        assertEquals(layout, full.toggleFullscreen(2))
    }
}

class TouchRouterTest {
    private val layout = BoxLayout(BoxScreen(1000, 500, 160), listOf(1, 2), BoxPreset.DUO_50_50)
    private val seen = ArrayList<PaneTouch>()
    private val router = BoxTouchRouter { seen += it }
    private fun touch(action: TouchAction, vararg points: TouchPoint, index: Int = 0, mayTouch: (Int) -> Boolean = { true }) =
        router.onTouch(CarTouch(action, points.toList(), index), layout, mayTouch)

    @Test fun `a finger keeps its pane and uses its coordinates`() {
        touch(DOWN, TouchPoint(0, 600, 50))
        touch(MOVE, TouchPoint(0, 400, 60))
        touch(UP, TouchPoint(0, 400, 60))
        assertEquals(listOf(PaneTouch(2, 0, DOWN, 100, 50), PaneTouch(2, 0, MOVE, -100, 60), PaneTouch(2, 0, UP, -100, 60)), seen)
    }

    @Test fun `two fingers drive two panes`() {
        touch(DOWN, TouchPoint(0, 10, 10))
        touch(DOWN, TouchPoint(0, 10, 10), TouchPoint(1, 510, 10), index = 1)
        touch(MOVE, TouchPoint(0, 20, 10), TouchPoint(1, 530, 10))
        touch(UP, TouchPoint(0, 20, 10), TouchPoint(1, 530, 10), index = 0)
        touch(MOVE, TouchPoint(1, 540, 10))
        assertEquals(
            listOf(1 to DOWN, 2 to DOWN, 1 to MOVE, 2 to MOVE, 1 to UP, 2 to MOVE), seen.map { it.pane to it.action }
        )
    }

    @Test fun `a parked-only pane is dead while driving and lets go mid-drag`() {
        touch(DOWN, TouchPoint(0, 600, 50), mayTouch = { it != 2 })
        assertTrue(seen.isEmpty())
        touch(DOWN, TouchPoint(0, 600, 50))
        touch(MOVE, TouchPoint(0, 610, 50), mayTouch = { it != 2 })
        touch(MOVE, TouchPoint(0, 620, 50))
        assertEquals(listOf(DOWN, CANCEL), seen.map { it.action })
    }

    @Test fun `cancel releases everything once`() {
        touch(DOWN, TouchPoint(0, 10, 10))
        touch(CANCEL)
        router.cancelAll()
        assertEquals(listOf(DOWN, CANCEL), seen.map { it.action })
    }
}

class SafetyGateTest {
    @Test fun `silence is not parked`() = assertFalse(BoxSafetyGate.isParked(VehicleSignals()))
    @Test fun `parking brake alone is not enough`() = assertFalse(BoxSafetyGate.isParked(VehicleSignals(parkingBrake = true, inPark = true)))
    @Test fun `any restriction blocks`() = assertFalse(BoxSafetyGate.isParked(VehicleSignals(restrictions = 1, parkingBrake = true)))
    @Test fun `moving blocks either way`() {
        assertFalse(BoxSafetyGate.isParked(VehicleSignals(restrictions = 0, speedMetersPerSecond = 1f)))
        assertFalse(BoxSafetyGate.isParked(VehicleSignals(restrictions = 0, speedMetersPerSecond = -1f)))
        assertFalse(BoxSafetyGate.isParked(VehicleSignals(restrictions = 0, speedMetersPerSecond = Float.NaN)))
    }
    @Test fun `gear outranks the brake`() {
        assertFalse(BoxSafetyGate.isParked(VehicleSignals(restrictions = 0, inPark = false, parkingBrake = true)))
        assertTrue(BoxSafetyGate.isParked(VehicleSignals(restrictions = 0, inPark = true, parkingBrake = false)))
    }
    @Test fun `brake off blocks when there is no gear`() = assertFalse(BoxSafetyGate.isParked(VehicleSignals(restrictions = 0, parkingBrake = false)))
    @Test fun `unrestricted standstill is parked`() = assertTrue(BoxSafetyGate.isParked(VehicleSignals(restrictions = 0, speedMetersPerSecond = 0f)))
}

class ReconnectPolicyTest {
    private val lost = EndReason.LinkLost("cable")

    @Test fun `backs off, then gives up, and starts over after a good session`() {
        val policy = ReconnectPolicy()
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 16000L, null), List(6) { policy.nextDelayMs(lost) })
        policy.onConnected()
        assertEquals(1000L, policy.nextDelayMs(lost))
    }

    @Test fun `never knocks again on a door that said no`() {
        listOf(EndReason.AuthRefused(-3), EndReason.HeadUnitNotTrusted("ab"), EndReason.Stopped, EndReason.HeadUnitSaidBye, EndReason.Unsupported("x"))
            .forEach { assertNull(ReconnectPolicy().nextDelayMs(it)) }
    }
}
