package dev.autobridge.boxmode.safety

/**
 * What the head unit has said about the vehicle so far; null means it has not said.
 *
 * [restrictions] is the head unit's own driving-status bit set, 0 meaning unrestricted.
 */
data class VehicleSignals(
    val restrictions: Int? = null,
    val speedMetersPerSecond: Float? = null,
    val parkingBrake: Boolean? = null,
    val inPark: Boolean? = null,
    val night: Boolean? = null
)

/**
 * Decides whether parked-only content (browser, video, typing) may be shown and touched.
 *
 * Fails closed, and stands alone on purpose. The app's `SafetyEnforcement` currently only reports
 * motion (`BLOCK_WHEN_MOVING` is false) and its builds select a simulated, parked vehicle
 * (`DHU_TEST_MODE`), so Box Mode takes nothing from it, and has no bypass.
 */
object BoxSafetyGate {
    /** The same noise floor as the app's `SpeedPolicy`. */
    private const val STANDSTILL = 0.05f

    /**
     * Parked needs the head unit to say "unrestricted" and no other signal to disagree. An
     * automatic in Park with the handbrake off is parked; a handbrake alone while a gear other
     * than Park is reported is not.
     */
    fun isParked(signals: VehicleSignals): Boolean {
        if (signals.restrictions != 0) return false
        val speed = signals.speedMetersPerSecond
        if (speed != null && !(kotlin.math.abs(speed) < STANDSTILL)) return false
        return signals.inPark ?: signals.parkingBrake ?: true
    }
}
