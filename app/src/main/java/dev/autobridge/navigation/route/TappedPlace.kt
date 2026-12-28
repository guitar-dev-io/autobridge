package dev.autobridge.navigation.route

import android.content.Context
import dev.autobridge.R

/** A place the map shows by itself; [name] is null where OpenStreetMap has none. */
data class TappedPlace(val kind: MapPlace, val point: GeoPoint, val name: String?) {
    val kindName: Int
        get() = when (kind) {
            MapPlace.FUEL -> R.string.route_near_fuel
            MapPlace.CHARGING -> R.string.route_near_charging
            MapPlace.PARKING -> R.string.route_near_parking
            MapPlace.TOILETS -> R.string.route_place_toilets
        }

    /** What it is called, then what kind of place it is. */
    fun destination(context: Context): Destination {
        val what = context.getString(kindName)
        return Destination(point, listOfNotNull(name, what).distinct().joinToString(", "))
    }

    companion object {
        /** [known] with the address looked up for its point; the name on the map stays the first part. */
        fun withAddress(known: Destination, found: Destination?): Destination {
            val have = known.label.split(", ")
            val more = found?.label?.split(", ").orEmpty().filter { it.isNotBlank() && it !in have }
            return known.copy(label = (have + more).joinToString(", "))
        }
    }
}
