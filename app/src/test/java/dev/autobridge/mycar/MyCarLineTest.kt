package dev.autobridge.mycar

import dev.autobridge.mycar.MyCarFacts.Tone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MyCarLineTest {
    private val parked = MyCarLine("Parked 2 h ago")
    private val later = MyCarLine("Oil · in 3,000 km", Tone.NORMAL)
    private val overdue = MyCarLine("Oil · 300 km over", Tone.ALERT)
    private val soon = MyCarLine("Oil · in 200 km", Tone.WARN)
    private val live = MyCarLine("Coolant 88 °C")
    private val hot = MyCarLine("Coolant 121 °C", Tone.ALERT)

    private fun choose(service: MyCarLine?, parking: MyCarLine?, now: MyCarLine?) =
        MyCarLine.choose(MyCarLine.Stored(service, parking), now)

    @Test fun whatNeedsActingOnComesFirst() {
        assertEquals(hot, choose(overdue, parked, hot))
        assertEquals(overdue, choose(overdue, parked, live))
        assertEquals(soon, choose(soon, parked, live))
    }

    @Test fun thenTheCarThenWhereItIsThenTheNextService() {
        assertEquals(live, choose(later, parked, live))
        assertEquals(parked, choose(later, parked, null))
        assertEquals(later, choose(later, null, null))
        assertNull(choose(null, null, null))
    }

    @Test fun anOldSpotIsNotWhereTheCarIs() {
        val now = 100L * 24 * 60 * 60 * 1000
        assertTrue(MyCarLine.parkingIsCurrent(now - MyCarLine.PARKING_MAX_AGE_MS, now))
        assertFalse(MyCarLine.parkingIsCurrent(now - MyCarLine.PARKING_MAX_AGE_MS - 1, now))
    }
}
