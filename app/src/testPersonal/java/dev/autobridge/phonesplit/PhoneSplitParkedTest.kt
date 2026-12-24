package dev.autobridge.phonesplit

import dev.autobridge.safety.ParkingStateStore.State
import dev.autobridge.speed.SpeedOrigin.CAR
import dev.autobridge.speed.SpeedOrigin.GPS
import dev.autobridge.speed.SpeedSample
import org.junit.Assert.assertEquals
import org.junit.Test

class PhoneSplitParkedTest {
    private val now = 100_000L
    private fun state(vararg samples: SpeedSample) = PhoneSplitParked.state(samples.toList(), now)

    @Test
    fun `no reading is not parked`() {
        assertEquals(State.UNKNOWN, state())
        assertEquals(State.UNKNOWN, state(SpeedSample(0f, CAR, valid = false, timestampMs = now)))
    }

    @Test
    fun `a stale zero is not parked`() {
        assertEquals(State.PARKED, state(SpeedSample(0f, CAR, true, now - PhoneSplitParked.FRESH_MS)))
        assertEquals(State.UNKNOWN, state(SpeedSample(0f, CAR, true, now - PhoneSplitParked.FRESH_MS - 1)))
    }

    @Test
    fun `the car decides while it is fresh, then GPS`() {
        val gpsMoving = SpeedSample(30f, GPS, true, now)
        assertEquals(State.PARKED, state(SpeedSample(0f, CAR, true, now), gpsMoving))
        assertEquals(State.MOVING, state(SpeedSample(0f, CAR, true, now - 10_000), gpsMoving))
        assertEquals(State.MOVING, state(SpeedSample(30f, CAR, true, now), SpeedSample(0f, GPS, true, now)))
    }

    @Test
    fun `GPS jitter is parked, creeping is not, and the car's own creep never is`() {
        assertEquals(State.PARKED, state(SpeedSample(0.6f, GPS, true, now)))
        assertEquals(State.MOVING, state(SpeedSample(3f, GPS, true, now)))
        assertEquals(State.MOVING, state(SpeedSample(0.6f, CAR, true, now)))
    }
}
