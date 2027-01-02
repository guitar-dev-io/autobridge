package dev.autobridge.obd

import dev.autobridge.obd.profile.BuiltInProfiles

/**
 * Which car the gauges read, when there may be more than one. The car profile in use
 * ([dev.autobridge.profile.CarProfile]) decides, so choosing the car once serves both.
 */
object GaugeCar {
    /** A car and its gauge set. A null [profileId] means the set that suits [vehicle]. */
    data class Choice(val vehicle: Vehicle?, val profileId: String?)

    /**
     * [own] is what was chosen for the car profile in use, and wins. Next is [named], the car the
     * profile's text names, unless [shared] (chosen with no profile in use) is that same car: it
     * may also know the engine and a gauge set picked by hand. Otherwise every car uses [shared].
     */
    fun resolve(own: Choice?, named: Vehicle?, shared: Choice): Choice = when {
        own != null -> own
        named == null || shared.vehicle?.let { covers(it, named) } == true -> shared
        else -> Choice(named, null)
    }

    /** The gauge set that suits [car]; the generic one with no car. */
    fun suggested(car: Vehicle?): String = car?.let(BuiltInProfiles::idFor) ?: BuiltInProfiles.GENERIC_ID

    /**
     * The gauge set after the car goes from [old] to [new]: the [current] one, which may have been
     * picked by hand, unless the set that suits the car is no longer the same.
     */
    fun profileAfter(old: Vehicle?, new: Vehicle?, current: String): String =
        suggested(new).let { if (it == suggested(old)) current else it }

    private fun covers(car: Vehicle, named: Vehicle): Boolean =
        car.make == named.make &&
            (named.model == null || car.model == named.model) &&
            (named.year == null || car.year == named.year)
}
