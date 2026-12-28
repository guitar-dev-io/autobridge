package dev.autobridge.navigation.route

import dev.autobridge.display.SystemStats.Heat

/**
 * How often a map draws. Frames are most of what a map costs, and heat: on a Xiaomi 12 the car's
 * full map took about 110% of a core with 20 steps under a cap of 30 frames, 77% with both at 20 and
 * 56% with 15 steps. So the car gets the smooth pace where the picture turns and closes in, at a
 * junction, and a calmer one along the road.
 */
data class MapPace(
    /** The most the map may draw, a finger moving it included. */
    val fps: Int,
    /** How often the vehicle and the following camera move. In the car as often as [fps]: any frame between two steps shows nothing new. */
    val steps: Int
) {
    companion object {
        fun of(car: Boolean, compact: Boolean, scene: MapScene, heat: Heat): MapPace = when {
            compact -> MapPace(20, 10)
            car -> when {
                heat != Heat.OK && scene != MapScene.JUNCTION || heat == Heat.HOT -> MapPace(20, 15)
                heat == Heat.OK && scene == MapScene.JUNCTION -> MapPace(30, 30)
                else -> MapPace(20, 20)
            }
            // Held in the hand and looked at closely.
            heat == Heat.HOT -> MapPace(30, 20)
            heat == Heat.WARM -> MapPace(60, 30)
            else -> MapPace(60, 40)
        }
    }
}
