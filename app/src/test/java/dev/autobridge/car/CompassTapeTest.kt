package dev.autobridge.car

import org.junit.Assert.assertEquals
import org.junit.Test

class CompassTapeTest {
    @Test fun theHeadingSitsInTheMiddle() {
        val middle = CompassTape.ticks(90f).single { it.position == 0.5f }
        assertEquals("E", middle.label)
    }

    @Test fun theTapeCarriesOnAcrossNorth() {
        val labels = CompassTape.ticks(350f).mapNotNull { it.label }
        assertEquals(listOf("NW", "N", "NE"), labels)
    }

    @Test fun everyMarkIsOnTheTape() {
        for (heading in 0 until 360) {
            val ticks = CompassTape.ticks(heading.toFloat())
            assert(ticks.size in 8..9) { "$heading: ${ticks.size}" }
            assert(ticks.all { it.position in 0f..1f }) { "$heading" }
        }
    }
}
