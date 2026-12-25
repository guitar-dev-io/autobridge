package dev.autobridge

import dev.autobridge.input.UhidTouchReport
import dev.autobridge.input.UhidTouchReport.Finger
import dev.autobridge.input.UhidTouchReport.Screen
import org.junit.Assert.assertEquals
import org.junit.Test

class UhidTouchReportTest {
    private val upright = Screen(1080, 2400, 0)

    @Test fun cornersFollowTheWayThePhoneIsHeld() {
        assertEquals(0 to 0, UhidTouchReport.onPanel(0, 0, upright))
        assertEquals(32_767 to 32_767, UhidTouchReport.onPanel(1079, 2399, upright))
        // Turned left (ROTATION_90): the picture's top left is the panel's top right.
        assertEquals(32_767 to 0, UhidTouchReport.onPanel(0, 0, Screen(2400, 1080, 1)))
        assertEquals(32_767 to 32_767, UhidTouchReport.onPanel(0, 0, Screen(1080, 2400, 2)))
        assertEquals(0 to 32_767, UhidTouchReport.onPanel(0, 0, Screen(2400, 1080, 3)))
    }

    @Test fun reportHoldsEveryFingerAndTheirCount() {
        val event = UhidTouchReport.inputEvent(listOf(Finger(0, true, 1079, 0), Finger(3, false, 0, 2399)), upright)
        assertEquals(6 + UhidTouchReport.SIZE, event.size)
        assertEquals(listOf<Byte>(12, 0, 0, 0, 31, 0), event.take(6))
        assertEquals(listOf<Byte>(1, 0, -1, 127, 0, 0), event.slice(6..11))
        assertEquals(listOf<Byte>(0, 3, 0, 0, -1, 127), event.slice(12..17))
        assertEquals(2.toByte(), event.last())
    }

    @Test fun descriptorMatchesTheReportSize() {
        val map = UhidTouchReport.descriptor()
        var size = 0; var count = 0; var bits = 0; var i = 0
        while (i < map.size) {
            val head = map[i].toInt() and 0xFF
            val length = head and 3
            val value = if (length > 0) map[i + 1].toInt() and 0xFF else 0
            when (head and 0xFC) { 0x74 -> size = value; 0x94 -> count = value; 0x80 -> bits += size * count }
            i += 1 + length
        }
        assertEquals(UhidTouchReport.SIZE * 8, bits)
        assertEquals(4 + 256 + 4 + 16 + 4096, UhidTouchReport.createEvent("x").size)
    }
}
