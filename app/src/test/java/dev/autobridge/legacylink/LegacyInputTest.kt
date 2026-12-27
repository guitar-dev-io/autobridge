package dev.autobridge.legacylink

import dev.autobridge.input.UhidTouchReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LegacyInputTest {
    private fun assertPoint(x: Float, y: Float, actual: Pair<Float, Float>) {
        assertEquals(x, actual.first, 0.001f)
        assertEquals(y, actual.second, 0.001f)
    }

    @Test fun calibrationRecoversOffsetAndScale() {
        val distort = { p: Pair<Float, Float> -> (p.first * 0.8f + 0.05f) to (p.second * 0.9f + 0.02f) }
        val solved = TouchCalibration.solve(TouchCalibration.TARGETS.map(distort))!!
        assertPoint(0.3f, 0.7f, distort(0.3f to 0.7f).let { solved.map(it.first, it.second) })
        assertEquals(solved, TouchCalibration.decode(solved.encode()))
    }

    @Test fun calibrationRecoversAMirroredQuarterTurnedPanel() {
        val turned = { p: Pair<Float, Float> -> p.second to p.first }
        val solved = TouchCalibration.solve(TouchCalibration.TARGETS.map(turned))!!
        assertPoint(0.25f, 0.75f, solved.map(0.75f, 0.25f))
    }

    @Test fun calibrationRefusesMeaninglessTaps() {
        assertNull(TouchCalibration.solve(List(3) { 0.5f to 0.5f }))
        assertNull(TouchCalibration.solve(listOf(0.1f to 0.1f, 0.5f to 0.5f, 0.9f to 0.9f)))
        assertEquals(TouchCalibration.IDENTITY, TouchCalibration.decode("1,2"))
        assertEquals(TouchCalibration.IDENTITY, TouchCalibration.decode("a,b,c,d,e,f"))
    }

    @Test fun rotationMapping() {
        assertPoint(0.8f, 0.1f, TouchCalibration.rotation(1).map(0.1f, 0.2f))
        assertPoint(0.9f, 0.8f, TouchCalibration.rotation(2).map(0.1f, 0.2f))
        assertPoint(0.2f, 0.9f, TouchCalibration.rotation(3).map(0.1f, 0.2f))
        assertPoint(0.8f, 0.1f, TouchCalibration.IDENTITY.rotated(1).map(0.1f, 0.2f))
    }

    @Test fun tapAndDragSequence() {
        val tracker = ContactTracker()
        assertEquals(listOf(TouchAction.DOWN), tracker.update(listOf(Contact(0, 0.1f, 0.1f))).map { it.action })
        assertEquals(emptyList<TouchStep>(), tracker.update(listOf(Contact(0, 0.1f, 0.1f))))
        assertEquals(listOf(TouchAction.MOVE), tracker.update(listOf(Contact(0, 0.2f, 0.1f))).map { it.action })
        val up = tracker.update(listOf(Contact(0, 0.3f, 0.1f, down = false))).single()
        assertEquals(TouchAction.UP, up.action)
        assertEquals(0.3f, up.pointers.single().x, 0f)
    }

    @Test fun secondFingerUsesPointerActions() {
        val tracker = ContactTracker()
        tracker.update(listOf(Contact(0, 0.1f, 0.1f)))
        val second = tracker.update(listOf(Contact(0, 0.1f, 0.1f), Contact(1, 0.9f, 0.9f))).single()
        assertEquals(TouchAction.POINTER_DOWN, second.action)
        assertEquals(1, second.actionIndex)
        val firstLifts = tracker.update(listOf(Contact(1, 0.9f, 0.9f))).single()
        assertEquals(TouchAction.POINTER_UP, firstLifts.action)
        assertEquals(0, firstLifts.actionIndex)
        assertEquals(listOf(TouchAction.UP), tracker.update(emptyList()).map { it.action })
    }

    @Test fun cancelEndsAGesture() {
        val tracker = ContactTracker()
        tracker.update(listOf(Contact(0, 0.1f, 0.1f)))
        assertEquals(TouchAction.CANCEL, tracker.cancel().single().action)
        assertEquals(emptyList<TouchStep>(), tracker.cancel())
    }

    /** The decoder reads exactly what the existing UHID encoder writes. */
    @Test fun hidReportRoundTrip() {
        val screen = UhidTouchReport.Screen(width = 1001, height = 501, rotation = 0)
        val event = UhidTouchReport.inputEvent(
            listOf(UhidTouchReport.Finger(3, true, 500, 100), UhidTouchReport.Finger(4, false, 1000, 500)), screen,
        )
        val contacts = HidDigitizerReport.decode(event)
        assertNotNull(contacts)
        assertEquals(2, contacts!!.size)
        assertEquals(3, contacts[0].id)
        assertEquals(0.5f, contacts[0].x, 0.001f)
        assertEquals(0.2f, contacts[0].y, 0.001f)
        assertEquals(false, contacts[1].down)
        assertEquals(contacts, HidDigitizerReport.decode(event.copyOfRange(6, event.size)))
    }

    @Test fun badReportsAreRefused() {
        assertNull(HidDigitizerReport.decode(ByteArray(7)))
        assertNull(HidDigitizerReport.decodeHex("zz"))
        assertNull(HidDigitizerReport.decode(ByteArray(31).also { it[30] = 9 }))
    }

    /** The simulator's Bluetooth backends declare the same device; see hid_backends.py. */
    @Test fun simulatorDescriptorMatchesTheUhidOne() {
        val finger = "050d0922a102094215002501750195018102950781030951257f7508" +
            "95018102050126ff7f75100930810209318102c0"
        val expected = "050d0904a101" + finger.repeat(5) + "050d095415002505750895018102c0"
        val actual = dev.autobridge.input.UhidTouchReport.descriptor().joinToString("") { "%02x".format(it) }
        assertEquals(expected, actual)
    }
}
