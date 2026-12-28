package dev.autobridge.navigation.route

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleTurnTest {
    @Test
    fun `a followed vehicle points straight up whatever the road and the tilt`() {
        for (road in 0..359 step 7) for (tilt in listOf(0.0, 45.0, 60.0)) {
            assertTrue(abs(Geo.turn(0.0, MapCamera.onScreen(road.toDouble(), road.toDouble(), tilt))) < 1e-6)
        }
    }

    @Test
    fun `a flat map shows the plain difference and a tilted one leans it outwards`() {
        assertEquals(45.0, MapCamera.onScreen(75.0, 30.0, 0.0), 1e-6)
        assertEquals(90.0, MapCamera.onScreen(120.0, 30.0, 60.0), 1e-6)
        assertTrue(MapCamera.onScreen(75.0, 30.0, 60.0) > 60)
    }
}
