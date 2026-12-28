package dev.autobridge.navigation.route

import dev.autobridge.obd.Gauge
import dev.autobridge.obd.Telemetry
import dev.autobridge.speed.ObdSpeedSource
import org.junit.Assert.*
import org.junit.Test

class MotionWiringTest {
    private fun drawn(refresh: Float, fps: Int, seconds: Int = 2): List<Long> {
        val pace = FramePace()
        val period = 1e9 / refresh
        return (1..(refresh * seconds).toInt()).map { (it * period).toLong() + 1_000_000_000 }.filter { pace.due(it, refresh, fps) }
    }

    @Test fun framesAreEvenAtEveryRefreshRate() {
        for ((refresh, every) in listOf(60f to 2, 90f to 3, 120f to 4, 30f to 1)) {
            val gaps = drawn(refresh, 30).zipWithNext { a, b -> ((b - a) * refresh / 1e9).let { Math.round(it).toInt() } }.toSet()
            assertEquals("$refresh Hz", setOf(every), gaps)
        }
        assertEquals(30, drawn(60f, 15).size)
    }

    @Test fun aPauseIsNotAStep() {
        val pace = FramePace()
        pace.due(1_000_000_000, 60f, 30)
        pace.rest()
        assertTrue(pace.due(9_000_000_000, 60f, 30))
        assertEquals(1.0 / 30, pace.seconds, 1e-9)
    }

    @Test fun turningIsMeasuredAboutTheVerticalHoweverThePhoneIsMounted() {
        val right = -0.5f // rad/s about "up": clockwise from above is negative.
        assertEquals(28.6, MotionSensors.clockwise(floatArrayOf(0f, 0f, right), floatArrayOf(0f, 0f, 9.8f))!!, 0.1)
        assertEquals(28.6, MotionSensors.clockwise(floatArrayOf(0f, right, 0f), floatArrayOf(0f, 9.8f, 0f))!!, 0.1)
        assertEquals(28.6, MotionSensors.clockwise(floatArrayOf(-right, 0f, 0f), floatArrayOf(-9.8f, 0f, 0f))!!, 0.1)
        // Rolling over a bump is no turn, and in free fall there is no up.
        assertEquals(0.0, MotionSensors.clockwise(floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, 0f, 9.8f))!!, 1e-6)
        assertNull(MotionSensors.clockwise(floatArrayOf(0f, 0f, 1f), floatArrayOf(0f, 0f, 1f)))
    }

    @Test fun obdSpeedIsRealAndFreshOrAbsent() {
        val telemetry = Telemetry().with(Gauge.SPEED, 72f, 10_000)
        assertEquals(72f, ObdSpeedSource.reading(telemetry, demo = false, nowMs = 11_000)!!.value)
        assertNull(ObdSpeedSource.reading(telemetry, demo = true, nowMs = 11_000))
        assertNull(ObdSpeedSource.reading(telemetry, demo = false, nowMs = 30_000))
        assertNull(ObdSpeedSource.reading(Telemetry(), demo = false, nowMs = 11_000))
    }
}
