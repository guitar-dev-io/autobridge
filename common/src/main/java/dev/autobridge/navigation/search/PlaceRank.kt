package dev.autobridge.navigation.search

import dev.autobridge.navigation.route.Geo
import dev.autobridge.navigation.route.GeoPoint
import dev.autobridge.navigation.route.Suggestion

/**
 * Several sources' answers as one list: a place more than one of them found is shown once, and
 * the best match for what was typed comes first.
 */
object PlaceRank {
    /** Things that share the name of the place they serve, and are seldom what is meant. */
    private val MINOR = setOf("bus_stop", "platform", "stop", "stop_position", "parking", "parking_entrance", "parking_space",
        "footway", "path", "steps", "service", "construction", "proposed", "pier", "information", "atm", "bicycle_parking",
        "ferry_terminal", "motorcycle_parking", "subway_entrance", "taxi")
    private val STOPS = setOf("bus_stop", "platform", "stop", "stop_position", "station", "halt", "ferry_terminal", "pier", "subway_entrance")
    private val TOWNS = setOf("city", "town", "administrative", "province", "state")
    private val ROADS = setOf("road", "motorway", "trunk", "primary", "secondary", "tertiary", "residential", "unclassified", "service",
        "living_street", "motorway_link", "trunk_link", "primary_link", "secondary_link", "minor")

    private const val SAME_SPOT_M = 40.0
    private const val SAME_SITE_M = 250.0
    private const val SAME_ROAD_M = 5_000.0

    /** Farther than anyone drives. */
    private const val ASTRAY_M = 2_000_000.0
    private const val GUESS = 25.0

    /** Best match for [query] first. Each list in [sources] is in its source's own order, which counts too. */
    fun merge(query: String, here: GeoPoint?, sources: List<List<Suggestion>>, limit: Int): List<Suggestion> {
        val wanted = Wanted(query)
        return join(sources).filterNot { wanted.astray(it.place, here) }
            .sortedByDescending { it.agreed + wanted.score(it.place, here) }.map { it.place }.take(limit)
    }

    /** Whether [it] is named or addressed like [query], and not only a server's guess at it. */
    fun fits(query: String, it: Suggestion): Boolean = Wanted(query).fits(it)

    /** Places of one kind, nearest first. */
    fun nearest(here: GeoPoint, sources: List<List<Suggestion>>, limit: Int): List<Suggestion> =
        join(sources).map { it.place }.sortedBy { Geo.distance(here, it.place.point) }.take(limit)

    /** [key] is the folded name, worked out once: it is compared with every other. */
    private class Group(var place: Suggestion, var key: String, var agreed: Double)

    private fun join(sources: List<List<Suggestion>>): List<Group> {
        val groups = ArrayList<Group>()
        for (list in sources) {
            val counted = HashSet<Group>()
            list.forEachIndexed { index, item ->
                val key = PlaceText.squeeze(item.name)
                val group = groups.firstOrNull { same(it.place, item, it.key, key) }?.also {
                    it.place = better(it.place, item)
                    if (it.place.name == item.name) it.key = key
                } ?: Group(item, key, 0.0).also { groups += it }
                // A place found by two sources gains from both, but only once from each.
                if (counted.add(group)) group.agreed += 15.0 / (1 + index)
            }
        }
        return groups
    }

    internal fun same(a: Suggestion, b: Suggestion, one: String = PlaceText.squeeze(a.name), other: String = PlaceText.squeeze(b.name)): Boolean {
        if (a.osmId != null && a.osmId == b.osmId) return true
        val apart = Geo.distance(a.place.point, b.place.point)
        if (apart > SAME_ROAD_M) return false
        if (one != other) {
            return apart < SAME_SPOT_M && a.kind == b.kind && minOf(one.length, other.length) >= 4 && (one in other || other in one)
        }
        if (a.kind in ROADS && b.kind in ROADS) return true
        if (apart > SAME_SITE_M) return false
        // Two shops of one chain can stand on one street, each a point of its own.
        val points = a.osmId?.startsWith("N") == true && b.osmId?.startsWith("N") == true
        return apart < SAME_SPOT_M || !points || a.kind in STOPS || b.kind in STOPS
    }

    /** The one to show of two that are the same: the place itself before its bus stop, then the fuller address. */
    private fun better(a: Suggestion, b: Suggestion): Suggestion {
        val one = fuller(a, b)
        val names = (a.aka + b.aka).distinct()
        return if (one.aka == names) one else one.copy(aka = names)
    }

    private fun fuller(a: Suggestion, b: Suggestion): Suggestion {
        val minor = (a.kind in MINOR).compareTo(b.kind in MINOR)
        return if (minor != 0) (if (minor < 0) a else b) else if (b.place.label.count { it == ',' } > a.place.label.count { it == ',' }) b else a
    }

    private class Wanted(query: String) {
        private val raw = query.trim()
        private val whole = PlaceText.squeeze(query)
        private val words = PlaceText.words(query)

        fun score(it: Suggestion, here: GeoPoint?): Double {
            val text = text(it)
            val spelled = if (it.name.contains(raw, ignoreCase = true)) 5.0 else 0.0
            val near = here?.let { from -> 25.0 / (1 + Geo.distance(from, it.place.point) / 5_000) } ?: 0.0
            val kind = if (it.kind in MINOR) -15.0 else if (it.kind in TOWNS) 10.0 else 0.0
            return text + spelled + near + kind
        }

        /** Typo-tolerant servers answer words that name nothing with a stray match on the other side of the world. */
        fun astray(it: Suggestion, here: GeoPoint?): Boolean =
            here != null && text(it) <= GUESS && Geo.distance(here, it.place.point) > ASTRAY_M

        fun fits(it: Suggestion): Boolean = text(it) > GUESS

        private fun text(it: Suggestion): Double = (it.aka + PlaceText.squeeze(it.name)).distinct().maxOf { name -> fit(it, name) }

        private fun fit(it: Suggestion, name: String): Double = when {
            whole.isEmpty() -> 0.0
            // A town is what is meant even from far away; of shops with one name it is the near one.
            name == whole -> if (it.kind in TOWNS) 110.0 else 90.0
            name.startsWith(whole) -> 80.0
            PlaceText.words(it.name).any { word -> word.startsWith(whole) } -> 65.0
            whole in name -> 60.0
            PlaceText.squeeze(it.place.label).let { label -> words.all { word -> word in label } } -> if (words.first() in name) 55.0 else 40.0
            // Only the server knows why: another language, or a typing mistake it saw through.
            else -> GUESS
        }
    }
}
