package dev.autobridge.obd

import android.content.Context

/** How soon a trouble code deserves attention. */
enum class DtcUrgency { HIGH, MEDIUM, LOW }

/** What is known about one code. [urgency] is null when it depends on the car or is not known. */
data class DtcInfo(val description: String, val urgency: DtcUrgency? = null)

/**
 * What each trouble code means, in English, from three lists shipped in assets.
 *
 * `dtc/generic_dtc_codes.csv` holds about 2,860 codes the standard (SAE J2012) defines, which mean
 * the same on every make. It comes from OBD2 Reader (MIT). `dtc/ford_dtc_codes.csv` comes from the
 * Ford OBD2 Smart Gauge project, used with its maintainer's permission. `dtc/maker_dtc_codes.txt`, also from OBD2
 * Reader, holds codes makers published for particular models, years and engines. All are credited
 * in the README. A maker-specific code means something else on each make, so the Ford list explains
 * those only on a Ford and the third list only on a car the maker named; on any other car such a
 * code has no description, and the screens say so.
 */
object DtcDatabase {
    private const val GENERIC_ASSET = "dtc/generic_dtc_codes.csv"
    private const val MAKER_ASSET = "dtc/maker_dtc_codes.txt"
    private const val FORD_ASSET = "dtc/ford_dtc_codes.csv"
    private val FORD_MAKES = setOf("ford", "lincoln", "mercury")

    /** A maker's own definition and the cars it is for; empty [models] or [engines] means all of them. */
    class MakerCode(
        val make: String,
        val years: IntRange,
        val models: List<String>,
        val engines: List<String>,
        val info: DtcInfo,
    ) {
        /** A limit the car is not known to meet counts as not met: no guessing from half a match. */
        fun fits(car: Vehicle): Boolean = make.equals(car.make, ignoreCase = true) &&
            car.year != null && car.year in years &&
            (models.isEmpty() || car.model != null && models.any { VehicleCatalog.sameModel(it, car.model) }) &&
            (engines.isEmpty() || engines.any { it.equals(car.engine, ignoreCase = true) })
    }

    /** The lists, and the rule for which one may speak about a code. */
    class Lists(
        private val generic: Map<String, DtcInfo>,
        private val ford: Map<String, String>,
        private val makers: Map<String, List<MakerCode>> = emptyMap(),
    ) {
        fun lookup(code: String, car: Vehicle?): DtcInfo? {
            val key = code.uppercase()
            if (key.length != 5) return null
            generic[key]?.let { return it }
            val fordApplies = Dtc(key, pending = false).generic || car?.make?.lowercase() in FORD_MAKES
            if (fordApplies) ford[key]?.let { return DtcInfo(it) }
            return car?.let { makers[key]?.firstOrNull { entry -> entry.fits(it) }?.info }
        }
    }

    @Volatile
    private var cache: Lists? = null

    /** What [code] means on [car] (null when nothing is known of it), or null. */
    fun lookup(context: Context, code: String, car: Vehicle?): DtcInfo? = load(context).lookup(code, car)

    private fun load(context: Context): Lists {
        cache?.let { return it }
        val assets = context.applicationContext.assets
        fun read(name: String) = runCatching { assets.open(name).bufferedReader().use { it.readText() } }.getOrDefault("")
        return Lists(parseGeneric(read(GENERIC_ASSET)), parse(read(FORD_ASSET)), parseMakers(read(MAKER_ASSET))).also { cache = it }
    }

    /**
     * `CODE,DESCRIPTION` lines; the header, blank lines and anything that is not a code are skipped,
     * and "No Fault" (P0000) is dropped because it describes the absence of a code.
     */
    fun parse(csv: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (line in csv.lineSequence()) {
            val comma = line.indexOf(',')
            if (comma < 5) continue
            val code = line.substring(0, comma).trim().uppercase()
            val description = line.substring(comma + 1).trim()
            if (!CODE.matches(code) || description.isEmpty() || code == "P0000") continue
            out[code] = description
        }
        return out
    }

    /** `CODE,URGENCY,DESCRIPTION` lines, the urgency being H, M, L or U (varies by car). */
    fun parseGeneric(csv: String): Map<String, DtcInfo> = parse(csv).mapNotNull { (code, rest) ->
        val description = rest.substringAfter(',', "").trim()
        if (description.isEmpty()) return@mapNotNull null
        code to DtcInfo(description, urgency(rest.substringBefore(',')))
    }.toMap()

    /** `code|make|years|models;...|engines;...|urgency|description` lines; anything else is skipped. */
    fun parseMakers(text: String): Map<String, List<MakerCode>> = text.lineSequence().mapNotNull { line ->
        val f = line.split('|')
        if (f.size != 7 || !CODE.matches(f[0])) return@mapNotNull null
        val years = VehicleCatalog.years(f[2]) ?: return@mapNotNull null
        fun list(value: String) = value.split(';').filter { it.isNotEmpty() }
        f[0] to MakerCode(f[1], years, list(f[3]), list(f[4]), DtcInfo(f[6], urgency(f[5])))
    }.groupBy({ it.first }, { it.second })

    private fun urgency(letter: String): DtcUrgency? = when (letter) {
        "H" -> DtcUrgency.HIGH
        "M" -> DtcUrgency.MEDIUM
        "L" -> DtcUrgency.LOW
        else -> null
    }

    private val CODE = Regex("[PCBU][0-9A-F]{4}")
}
