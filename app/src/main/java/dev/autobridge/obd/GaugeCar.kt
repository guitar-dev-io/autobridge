package dev.autobridge.obd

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

    private fun covers(car: Vehicle, named: Vehicle): Boolean =
        car.make == named.make &&
            (named.model == null || car.model == named.model) &&
            (named.year == null || car.year == named.year)
}
