package dev.autobridge.navigation.route

import dev.autobridge.navigation.Maneuver
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.tan

/** What the map is for at this moment; every map surface moves its camera by the same one. */
enum class MapScene { DRIVING, JUNCTION, OVERVIEW }

/** Where the camera looks from. Pure maths, shared by the live map and the drawn pictures. */
object MapCamera {
    private const val JUNCTION_S = 15.0
    private const val JUNCTION_MIN_M = 200.0
    private const val JUNCTION_MAX_M = 500.0

    /** How far before a turn the map closes in: about a quarter of a minute, within reason. */
    fun junctionM(speedMps: Float): Double = (speedMps * JUNCTION_S).coerceIn(JUNCTION_MIN_M, JUNCTION_MAX_M)

    fun scene(state: SessionState, speedMps: Float): MapScene {
        if (state.phase == SessionPhase.PREVIEW) return MapScene.OVERVIEW
        val progress = state.progress?.takeIf { state.guiding && !it.offRoute } ?: return MapScene.DRIVING
        val turns = progress.next.let { it != null && it.kind != Maneuver.STRAIGHT }
        return if (turns && progress.distanceToNextM < junctionM(speedMps)) MapScene.JUNCTION else MapScene.DRIVING
    }

    /** Above this, 80 km/h, a turn is prepared for from [FAST_M]. */
    const val FAST_MPS = 80f / 3.6f
    const val FAST_M = 2000.0

    /** Lanes are chosen before the turn is reached, so they show from twice as far, or from [FAST_M] on a fast road. */
    fun showsLanes(progress: RouteProgress, speedMps: Float): Boolean = !progress.offRoute &&
        if (progress.fast) progress.distanceToNextM <= FAST_M else progress.distanceToNextM < 2 * junctionM(speedMps)

    /** Wider with speed, in quarter steps so that a steady speed keeps a steady map. */
    fun zoom(scene: MapScene, speedMps: Float, distanceToNextM: Double?, auto: Boolean): Double = when {
        !auto -> 16.0
        scene == MapScene.JUNCTION -> if (distanceToNextM != null && distanceToNextM < 80) 17.5 else 17.0
        else -> ((16.5 - (speedMps - 8f).coerceIn(0f, 20f) / 20.0 * 1.75) * 4).roundToInt() / 4.0
    }

    /** Lower along the road ahead; more from above at a junction, where its shape matters. */
    fun tilt(scene: MapScene, guiding: Boolean): Double = when {
        scene == MapScene.OVERVIEW -> 0.0
        scene == MapScene.JUNCTION -> 45.0
        guiding -> 52.0
        else -> 45.0
    }

    data class Framed(val centre: GeoPoint, val zoom: Double)

    /** The flat, north-up view holding [points] in a [width] x [height] dp picture, clear of the insets. */
    fun fit(points: List<GeoPoint>, width: Double, height: Double, left: Double, top: Double, right: Double, bottom: Double): Framed? {
        if (points.isEmpty()) return null
        val roomX = width - left - right
        val roomY = height - top - bottom
        if (roomX <= 0 || roomY <= 0) return null
        val xs = points.map { (it.lon + 180) / 360 }
        val ys = points.map { mercator(it.lat) }
        val spanX = xs.max() - xs.min()
        val spanY = ys.max() - ys.min()
        // A MapLibre world is 512 dp wide at zoom 0.
        val scale = min(roomX / spanX.coerceAtLeast(1e-9), roomY / spanY.coerceAtLeast(1e-9))
        val zoom = (ln(scale / WORLD_DP) / ln(2.0)).coerceIn(2.0, 16.0)
        val world = WORLD_DP * Math.pow(2.0, zoom)
        // The middle of the free part is not the middle of the picture.
        val x = (xs.max() + xs.min()) / 2 - (left - right) / 2 / world
        val y = (ys.max() + ys.min()) / 2 - (top - bottom) / 2 / world
        return Framed(GeoPoint(Math.toDegrees(2 * atan(exp((0.5 - y) * 2 * PI)) - PI / 2), x * 360 - 180), zoom)
    }

    private fun mercator(lat: Double) = 0.5 - ln(tan(PI / 4 + Math.toRadians(lat) / 2)) / (2 * PI)

    private const val WORLD_DP = 512.0

    /** Where something heading for [bearing] points on the screen, clockwise from up, seen from a camera turned and tilted so. */
    fun onScreen(bearing: Double, camera: Double, tilt: Double): Double {
        val turn = Math.toRadians(bearing - camera)
        // The way ahead looks shorter the more the map is tilted; the way across does not.
        return Geo.wrap(Math.toDegrees(kotlin.math.atan2(kotlin.math.sin(turn), kotlin.math.cos(turn) * kotlin.math.cos(Math.toRadians(tilt)))))
    }
}
