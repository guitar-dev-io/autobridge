package dev.autobridge.navigation.search

import dev.autobridge.navigation.route.Destination
import dev.autobridge.navigation.route.Geo
import dev.autobridge.navigation.route.GeoPoint
import dev.autobridge.navigation.route.PlaceSource
import dev.autobridge.navigation.route.Suggestion
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos

/**
 * The names in a downloaded map, for searching without a network. It is made on the phone from
 * the map that is already there, so there is nothing more to download.
 *
 * One line a place: `folded names <tab> name <tab> English name <tab> lat,lon <tab> kind <tab> id`,
 * towns first. A search reads the file through; that takes a fraction of a second for a country
 * and, unlike an index of words, finds letters in the middle of Thai text, which has no spaces.
 */
class PlaceIndex(private val file: File) {
    /** Towns and districts, to say where a place is. */
    private val areas: List<Line> by lazy {
        val found = ArrayList<Line>()
        file.bufferedReader().useLines { lines ->
            for (line in lines) {
                if (line == END_OF_TOWNS) break
                Line.of(line)?.takeIf { it.kind in AREAS }?.let { found += it }
            }
        }
        found
    }

    /** Best first. [cancelled] is asked now and then, so that a superseded search stops. */
    fun search(query: String, here: GeoPoint?, language: String, limit: Int, cancelled: () -> Boolean = { false }): List<Suggestion> {
        val words = PlaceText.words(query)
        if (words.sumOf { it.length } < 2) return emptyList()
        val named = PlaceRank.merge(query, here, listOf(named(words, here, language, cancelled)), limit)
        if (words.size < 2 || named.size >= limit) return named
        return (named + inTown(words, language, limit, cancelled)).distinctBy { it.osmId ?: it.place }.take(limit)
    }

    private fun named(words: List<String>, here: GeoPoint?, language: String, cancelled: () -> Boolean): List<Suggestion> {
        val whole = words.joinToString("")
        // The longest word finds the line; the others may be in the name or say where it is.
        val best = Best(MOST)
        scan(words.maxBy { it.length }.toByteArray(), cancelled) { line ->
            val names = line.folded
            val held = words.count { it in names }
            val near = here?.let { Geo.distance(it, line.point) } ?: 0.0
            val fits = when {
                whole in names.split('|') -> 4
                names.startsWith(whole) || "|$whole" in names -> 3
                whole in names -> 2
                else -> 0
            }
            best.offer(line, held * 1_000.0 + fits * 100 + (if (line.kind in AREAS) 60 else 0) - near / (near + 20_000) * 90)
        }
        return best.sorted().mapNotNull { line ->
            val place = line.suggestion(language)
            // A word found neither in the name nor in where it is makes it another place.
            val label = line.folded + PlaceText.squeeze(place.place.label)
            place.takeIf { words.all { it in label } }
        }
    }

    /** "โลตัส ขอนแก่น": one word is a town, and the rest is looked for round it. */
    private fun inTown(words: List<String>, language: String, limit: Int, cancelled: () -> Boolean): List<Suggestion> {
        for (word in words.asReversed()) {
            val town = areas.filter { word in it.folded.split('|') }.minByOrNull { AREAS.indexOf(it.kind) } ?: continue
            val rest = words - word
            val kind = PlaceKinds.of(rest.joinToString(" "))
            val found = if (kind != null) nearby(kind, town.point, language, limit, cancelled = cancelled)
            else named(rest, town.point, language, cancelled).filter { Geo.distance(it.place.point, town.point) < NEARBY_M }
            val where = if (language != "th" && town.english.isNotEmpty()) town.english else town.name
            if (found.isNotEmpty()) return found.map { if (where in it.place.label) it else it.copy(place = it.place.copy(label = "${it.place.label}, $where")) }
        }
        return emptyList()
    }

    /** Places of one OpenStreetMap kind within [radiusM], nearest first. */
    fun nearby(kind: String, here: GeoPoint, language: String, limit: Int, radiusM: Double = NEARBY_M, cancelled: () -> Boolean = { false }): List<Suggestion> {
        val best = Best(limit)
        scan("\t$kind\t".toByteArray(), cancelled) { line ->
            val away = Geo.distance(here, line.point)
            if (line.kind == kind && away <= radiusM) best.offer(line, -away)
        }
        return best.sorted().map { it.suggestion(language) }
    }

    private fun Line.suggestion(language: String): Suggestion {
        val shown = if (language != "th" && english.isNotEmpty()) english else name
        val shrink = cos(Math.toRadians(point.lat))
        fun rough(it: Line) = abs(it.point.lat - point.lat) + abs(it.point.lon - point.lon) * shrink
        val area = areas.minByOrNull(::rough)?.takeIf { it.id != id && rough(it) < AREA_DEGREES }
            ?.let { if (language != "th" && it.english.isNotEmpty()) it.english else it.name }?.takeIf { it != shown }
        // The label is taken apart at its commas; one inside a name would split it.
        return Suggestion(Destination(point, listOfNotNull(shown, area).joinToString(", ") { it.replace(", ", " ") }), kind, PlaceSource.OFFLINE,
            id.ifEmpty { null }, folded.split('|'))
    }

    /** The lines that hold [wanted], in the folded names or, for a kind, in its column. */
    private fun scan(wanted: ByteArray, cancelled: () -> Boolean, visit: (Line) -> Unit) {
        val inNames = wanted[0] != TAB
        val skip = IntArray(256) { wanted.size }
        for (i in 0 until wanted.size - 1) skip[wanted[i].toInt() and 0xFF] = wanted.size - 1 - i
        val buffer = ByteArray(CHUNK)
        var held = 0
        file.inputStream().use { input ->
            while (!cancelled()) {
                val read = input.read(buffer, held, buffer.size - held)
                val filled = held + maxOf(read, 0)
                // Whole lines only; the last, unfinished one waits for the next part.
                var end = filled
                if (read >= 0) while (end > 0 && buffer[end - 1] != NEW_LINE) end--
                var at = 0
                while (at + wanted.size <= end) {
                    var i = wanted.size - 1
                    while (i >= 0 && buffer[at + i] == wanted[i]) i--
                    if (i >= 0) {
                        at += skip[buffer[at + wanted.size - 1].toInt() and 0xFF]
                        continue
                    }
                    var start = at
                    while (start > 0 && buffer[start - 1] != NEW_LINE) start--
                    var stop = at + 1
                    while (stop < end && buffer[stop] != NEW_LINE) stop++
                    if (!inNames || (start until at).none { buffer[it] == TAB }) {
                        Line.of(String(buffer, start, stop - start, Charsets.UTF_8))?.let(visit)
                    }
                    at = stop
                }
                if (read < 0) return
                held = filled - end
                if (held == buffer.size) return // A line this long is not ours.
                System.arraycopy(buffer, end, buffer, 0, held)
            }
        }
    }

    private class Line(val folded: String, val name: String, val english: String, val point: GeoPoint, val kind: String, val id: String) {
        companion object {
            fun of(text: String): Line? {
                val part = text.split('\t')
                if (part.size != 6) return null
                val lat = part[3].substringBefore(',').toDoubleOrNull() ?: return null
                val lon = part[3].substringAfter(',').toDoubleOrNull() ?: return null
                return Line(part[0], part[1], part[2], GeoPoint(lat, lon), part[4], part[5])
            }
        }
    }

    /** The [size] highest, without keeping the rest: "ร้าน" is in a hundred thousand names. */
    private class Best(private val size: Int) {
        private val queue = java.util.PriorityQueue<Pair<Double, Line>>(compareBy { it.first })
        fun offer(line: Line, score: Double) {
            if (queue.size >= size) {
                if (score <= queue.peek()!!.first) return
                queue.poll()
            }
            queue += score to line
        }

        fun sorted() = queue.sortedByDescending { it.first }.map { it.second }
    }

    companion object {
        /** Raised when the lines change, so an index made before is made anew. */
        const val FILE = "places.1.txt"
        const val NEARBY_M = 25_000.0
        private const val END_OF_TOWNS = "#"
        private const val AREA_DEGREES = 0.12
        private const val MOST = 60
        private const val CHUNK = 256 * 1024
        private const val TAB = '\t'.code.toByte()
        private const val NEW_LINE = '\n'.code.toByte()
        /** The larger first. */
        private val AREAS = listOf("province", "state", "city", "town", "suburb", "quarter")
        private val LAYERS = setOf("poi", "place", "aerodrome_label", "mountain_peak", "park", "transportation_name")
        private val KEEP = setOf("name", "name:th", "name:en", "name_en", "class", "subclass")

        /** Writes the index of [tiles] to [target], which appears only once it is whole. Takes from seconds to a minute. */
        @Throws(IOException::class)
        fun build(tiles: File, target: File, cancelled: () -> Boolean = { false }) {
            val body = File(target.path + ".body")
            val whole = File(target.path + ".new")
            try {
                val towns = StringBuilder()
                val roads = HashSet<String>()
                TileArchive(tiles).use { archive ->
                    body.bufferedWriter().use { out ->
                        archive.each { x, y, tile ->
                            if (cancelled()) throw IOException("cancelled")
                            tile.features(x, y, archive.zoom, LAYERS, KEEP) { write(it, towns, out, roads) }
                        }
                    }
                }
                whole.bufferedWriter().use { out ->
                    out.append(towns).append(END_OF_TOWNS).append('\n')
                    body.bufferedReader().use { it.copyTo(out) }
                }
                if (!whole.renameTo(target)) throw IOException("cannot move the index into place")
            } finally {
                body.delete()
                whole.delete()
            }
        }

        private fun write(it: TileFeature, towns: StringBuilder, out: BufferedWriter, roads: HashSet<String>) {
            fun clean(text: String?) = text.orEmpty().replace(Regex("[\\t\\r\\n]+"), " ").trim()
            val local = clean(it.facts["name"] ?: it.facts["name:th"])
            val english = clean(it.facts["name:en"] ?: it.facts["name_en"])
            val name = clean(it.facts["name:th"]).ifEmpty { local }.ifEmpty { english }.ifEmpty { return }
            val road = it.layer == "transportation_name"
            // A road is cut into thousands of pieces: one for every forty kilometres or so is enough to go there.
            if (road && !roads.add("$name ${(it.point.lat * 3).toInt()} ${(it.point.lon * 3).toInt()}")) return
            val folded = listOf(name, local, english).map(PlaceText::squeeze).filter { it.isNotEmpty() }.distinct().joinToString("|")
            if (folded.isEmpty()) return
            val kind = if (road) "road" else clean(it.facts["subclass"] ?: it.facts["class"]).ifEmpty { it.layer }
            val line = "$folded\t$name\t${english.takeIf { it != name }.orEmpty()}\t" +
                "%.5f,%.5f".format(Locale.US, it.point.lat, it.point.lon) + "\t$kind\t${if (road) "" else osmId(it.id)}\n"
            if (it.layer == "place") towns.append(line) else out.append(line)
        }

        /** Planetiler numbers a feature by its OpenStreetMap one: times ten, plus 1 for a node, 2 a way, 3 a relation. */
        private fun osmId(id: Long): String = when (id % 10) {
            1L -> "N${id / 10}"
            2L -> "W${id / 10}"
            3L -> "R${id / 10}"
            else -> ""
        }
    }
}
