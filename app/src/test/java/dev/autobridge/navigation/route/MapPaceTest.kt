package dev.autobridge.navigation.route

import dev.autobridge.display.SystemStats.Heat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MapPaceTest {
    private fun car(scene: MapScene, heat: Heat) = MapPace.of(car = true, compact = false, scene, heat)

    @Test
    fun `the car map is smooth at a junction and calm along the road`() {
        assertEquals(30, car(MapScene.JUNCTION, Heat.OK).steps)
        assertEquals(20, car(MapScene.DRIVING, Heat.OK).steps)
    }

    @Test
    fun `heat never makes a map draw more often`() {
        for (isCar in listOf(true, false)) for (compact in listOf(true, false)) for (scene in MapScene.entries) {
            val paces = Heat.entries.map { MapPace.of(isCar, compact, scene, it) }
            assertTrue(paces.zipWithNext().all { (cooler, hotter) -> hotter.fps <= cooler.fps && hotter.steps <= cooler.steps })
        }
        assertEquals(15, car(MapScene.JUNCTION, Heat.HOT).steps)
    }
}
