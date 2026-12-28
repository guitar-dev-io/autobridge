package dev.autobridge.navigation.route

/** How close and how tilted the following camera is: wider with speed, closer and flatter at a turn. */
object CameraPlan {
    /** Speed in m/s against zoom, slowest first. */
    private val BY_SPEED = listOf(0.0 to 16.8, 8.0 to 16.3, 14.0 to 15.4, 22.0 to 14.6, 33.0 to 13.8)
    private const val TURN_ZOOM = 17.2
    private const val NEAR_M = 80.0

    /** [toNextM] is null without a turn ahead. [coarse]: the position is the network's, not GPS. */
    fun zoom(speedMps: Double, toNextM: Double?, coarse: Boolean = false): Double {
        // A rough position is shown with more of the surroundings.
        if (coarse) return 15.0
        val cruising = bySpeed(speedMps)
        return cruising + (TURN_ZOOM - cruising) * nearness(speedMps, toNextM)
    }

    fun tilt(guiding: Boolean, speedMps: Double, toNextM: Double?): Double =
        if (!guiding) 45.0 else 60.0 - 15.0 * nearness(speedMps, toNextM)

    /** 0 far from the turn, 1 at it. The approach starts earlier the faster the car is. */
    private fun nearness(speedMps: Double, toNextM: Double?): Double {
        if (toNextM == null) return 0.0
        val far = NEAR_M + maxOf(150.0, speedMps * 12)
        return (1 - (toNextM - NEAR_M) / (far - NEAR_M)).coerceIn(0.0, 1.0)
    }

    private fun bySpeed(speed: Double): Double {
        val upper = BY_SPEED.indexOfFirst { it.first >= speed }
        if (upper == 0) return BY_SPEED.first().second
        if (upper < 0) return BY_SPEED.last().second
        val (s0, z0) = BY_SPEED[upper - 1]
        val (s1, z1) = BY_SPEED[upper]
        return z0 + (z1 - z0) * (speed - s0) / (s1 - s0)
    }
}
