package dev.autobridge.navigation.route

/**
 * A pressed search, over both servers: Nominatim knows addresses but needs the words nearly right,
 * Photon ([suggester], null while suggestions are off) forgives them. Their answers are put in one
 * list, those named like the words first. When nothing is, a brand written into the next word
 * ("โลตัสบางกรวย") is set apart, and "brand area" ("เมเจอร์ รัชโยธิน") is looked up in turn: the
 * area first, then the brand near it.
 */
class PlaceSearch(private val geocoder: NominatimGeocoder, private val suggester: PlaceSuggester?) {

    suspend fun search(query: String, here: GeoPoint? = null): List<Destination> {
        NominatimGeocoder.coordinates(query)?.let { return listOf(Destination(it, query.trim())) }
        return look(spelledOut(query), here)
    }

    private suspend fun look(text: String, here: GeoPoint?): List<Destination> {
        if (text.isEmpty()) return emptyList()
        var failure: RoutingException? = null
        val found = try {
            ask(text, here)
        } catch (error: RoutingException) {
            failure = error
            emptyList()
        }
        val ranked = rank(found, text, here)
        if (failure == null && ranked.none { matches(it.label, text) || holdsAll(it.label, text) }) {
            val apart = brandApart(text)
            if (apart != text) return (look(apart, here) + ranked).distinctBy { it.label }.take(MOST)
            nearArea(text, here).takeIf { it.isNotEmpty() }?.let { near -> return (near + ranked).distinctBy { it.label }.take(MOST) }
            // A name shared with its whole address: the name alone is what the map knows.
            val name = text.substringBefore(',').trim()
            if (ranked.isEmpty() && name.length >= PlaceSuggester.MIN_LETTERS && name != text) {
                return try { rank(ask(name, here), name, here) } catch (_: RoutingException) { emptyList() }
            }
        }
        if (ranked.isEmpty()) failure?.let { throw it }
        return ranked
    }

    /** Both servers' answers; fails only when neither has one. */
    private suspend fun ask(text: String, here: GeoPoint?): List<Suggestion> {
        val more = suggester?.suggest(text, here).orEmpty()
        val known = try {
            geocoder.search(text, here)
        } catch (error: RoutingException) {
            if (more.isEmpty()) throw error
            emptyList()
        }
        return known.map { Suggestion(it) } + more
    }

    private suspend fun nearArea(text: String, here: GeoPoint?): List<Destination> {
        val words = text.split(' ')
        if (words.size < 2) return emptyList()
        val area = words.last()
        val rest = words.dropLast(1).joinToString(" ")
        if (area.length < 3 || rest.length < PlaceSuggester.MIN_LETTERS) return emptyList()
        return try {
            val centre = rank(geocoder.search(area, here).map { Suggestion(it) }, area, here)
                .firstOrNull { matches(it.label, area) }?.point ?: return emptyList()
            ask(rest, centre).map { it.place }
                .filter { matches(it.label, rest) && Geo.distance(centre, it.point) < AREA_M }
                .distinctBy { it.label }
                .sortedBy { Geo.distance(centre, it.point) }
        } catch (_: RoutingException) {
            emptyList()
        }
    }

    companion object {
        private const val MOST = 12
        private const val OTHER = 4
        private const val AREA_M = 10_000.0
        private const val SAME_M = 150.0

        /** Not named like the words and farther than this, it is a chance likeness in another country. */
        private const val FAR_M = 300_000.0

        private val STOPS = setOf("bus_stop", "platform", "stop", "stop_position", "proposed")

        /** Short forms people type and the map does not hold, as the map writes them. */
        private val SHORT = listOf(
            Regex("""(^|\s)รพ\.?\s*(?=\S)""") to "$1โรงพยาบาล",
            Regex("""(^|\s)รร\.?\s*(?=\S)""") to "$1โรงเรียน",
            Regex("""(^|\s)ซ\.\s*(?=\S)""") to "$1ซอย",
            Regex("""(^|\s)ถ\.\s*(?=\S)""") to "$1ถนน",
            Regex("มหาลัย") to "มหาวิทยาลัย"
        )

        /** What people write into the area's name; Thai has no space to tell the two apart by. */
        private val BRANDS = listOf(
            "เทสโก้โลตัส", "โลตัส", "บิ๊กซี", "แม็คโคร", "เซ็นทรัล", "โรบินสัน", "เดอะมอลล์", "เมเจอร์", "โฮมโปร", "ไทวัสดุ",
            "เซเว่น", "ปตท", "เชลล์", "คาลเท็กซ์", "คาเฟ่อเมซอน", "สตาร์บัคส์", "เคเอฟซี", "แมคโดนัลด์",
            "โรงพยาบาล", "โรงเรียน", "มหาวิทยาลัย", "สถานีตำรวจ", "ตลาด"
        )

        internal fun brandApart(text: String): String {
            val brand = BRANDS.firstOrNull { text.startsWith(it) } ?: return text
            val rest = text.substring(brand.length)
            // A mark on the brand's last letter makes it another word; one or two letters are no area.
            return if (rest.length < 3 || !rest.first().isLetter()) text else "$brand $rest"
        }

        internal fun spelledOut(query: String): String =
            SHORT.fold(query.trim()) { text, (short, long) -> short.replace(text, long) }.replace(Regex("""\s+"""), " ")

        private fun plain(text: String) = text.lowercase().filter { it.isLetterOrDigit() || it.category == CharCategory.NON_SPACING_MARK }

        private fun name(label: String) = plain(label.substringBefore(','))

        /** Spaces and punctuation do not count: Thai names are written with and without. */
        internal fun matches(label: String, text: String): Boolean = name(label).contains(plain(text.substringBefore(',')))

        /** Every word stands somewhere in the address: a branch on the road that was asked for. */
        private fun holdsAll(label: String, text: String): Boolean {
            val words = text.split(' ', ',').map(::plain).filter { it.isNotEmpty() }
            val whole = plain(label)
            return words.size > 1 && words.all(whole::contains)
        }

        internal fun rank(found: List<Suggestion>, text: String, here: GeoPoint?): List<Destination> {
            val wanted = plain(text.substringBefore(','))
            fun place(each: Suggestion): Int {
                val name = name(each.place.label)
                return when {
                    !name.contains(wanted) -> if (holdsAll(each.place.label, text)) 3 else OTHER
                    each.kind in STOPS -> OTHER + 1
                    name == wanted -> 0
                    name.startsWith(wanted) -> 1
                    else -> 2
                }
            }
            val kept = mutableListOf<Suggestion>()
            // Stable, so each server's own order stands among equals.
            found.sortedBy(::place).forEach { each ->
                val abroad = place(each) == OTHER && here != null && Geo.distance(here, each.place.point) > FAR_M
                val twice = kept.any { name(it.place.label) == name(each.place.label) && Geo.distance(it.place.point, each.place.point) < SAME_M }
                if (!abroad && !twice) kept += each
            }
            return kept.map { it.place }.distinctBy { it.label }.take(MOST)
        }
    }
}
