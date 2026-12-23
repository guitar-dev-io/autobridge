package dev.autobridge.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SupportedPidsTest {
    // BE 3E B8 11: 01, 03-07, 0B-0F, 11, 13-15, 1C and "more after 20".
    private val first = SupportedPids.UNKNOWN.with(0, "SEARCHING...\r41 00 BE 3E B8 11\r\r")

    @Test fun theBitsSayWhichParametersExist() {
        for (pid in listOf(0x01, 0x05, 0x0C, 0x0D, 0x11, 0x1C)) assertTrue("$pid", first.mayAnswer(pid))
        for (pid in listOf(0x02, 0x0A, 0x10, 0x1F)) assertFalse("$pid", first.mayAnswer(pid))
        assertEquals(0x20, first.next(0))
    }

    @Test fun aBlockTheCarDidNotAnswerStaysUnknown() {
        assertTrue(first.mayAnswer("0142"))
        assertTrue(first.with(0x20, "NO DATA\r").mayAnswer("012F"))
        assertNull(first.with(0x20, "NO DATA\r").next(0x20))
    }

    @Test fun severalControlUnitsAreMerged() {
        val both = SupportedPids.UNKNOWN.with(0, "4100001800000\r41 00 00 18 00 00\r41 00 08 00 00 00\r")
        assertTrue(both.mayAnswer(0x0C) && both.mayAnswer(0x05))
        assertFalse(both.mayAnswer(0x04))
    }

    @Test fun aListWithoutSpeedOrRevsIsNotBelieved() {
        assertTrue(SupportedPids.UNKNOWN.with(0, "41 00 00 00 00 00\r").mayAnswer(0x05))
    }

    @Test fun aMakersOwnRequestMayAlwaysBeTried() {
        assertTrue(first.mayAnswer("221E1C"))
    }
}
