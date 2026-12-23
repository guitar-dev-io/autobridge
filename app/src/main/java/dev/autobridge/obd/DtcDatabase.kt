package dev.autobridge.obd

import android.content.Context

/** How soon a trouble code deserves attention. */
enum class DtcUrgency { HIGH, MEDIUM, LOW }

/** What is known about one code. [urgency] is null when it depends on the car or is not known. */
data class DtcInfo(val description: String, val urgency: DtcUrgency? = null)

/**
 * What each trouble code means, in English, from two lists shipped in assets.
 *
 * `dtc/generic_dtc_codes.csv` holds about 2,860 codes the standard (SAE J2012) defines, which mean
 * the same on every make. It comes from OBD2 Reader (MIT). `dtc/ford_dtc_codes.csv` comes from the
 * Ford OBD2 Smart Gauge project, used with its maintainer's permission. Both are credited in the
 * README. A maker-specific code means something else on each make, so the Ford list explains those
 * only when the car is a Ford; on any other car such a code has no description, and the screens say
 * so instead of showing Ford's meaning.
 */
object DtcDatabase {
    private const val GENERIC_ASSET = "dtc/generic_dtc_codes.csv"
    private const val FORD_ASSET = "dtc/ford_dtc_codes.csv"
    private val FORD_MAKES = setOf("ford", "lincoln", "mercury")

    /** The two lists, and the rule for which one may speak about a code. */
    class Lists(private val generic: Map<String, DtcInfo>, private val ford: Map<String, String>) {
        fun lookup(code: String, make: String?): DtcInfo? {
            val key = code.uppercase()
            if (key.length != 5) return null
            generic[key]?.let { return it }
            val fordApplies = Dtc(key, pending = false).generic || make?.lowercase() in FORD_MAKES
            return if (fordApplies) ford[key]?.let { DtcInfo(it) } else null
        }
    }

    @Volatile
    private var cache: Lists? = null

    /** What [code] means on a car of [make] (null when the make is not known), or null. */
    fun lookup(context: Context, code: String, make: String?): DtcInfo? = load(context).lookup(code, make)

    private fun load(context: Context): Lists {
        cache?.let { return it }
        val assets = context.applicationContext.assets
        fun read(name: String) = runCatching { assets.open(name).bufferedReader().use { it.readText() } }.getOrDefault("")
        return Lists(parseGeneric(read(GENERIC_ASSET)), parse(read(FORD_ASSET))).also { cache = it }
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
        val urgency = when (rest.substringBefore(',')) {
            "H" -> DtcUrgency.HIGH
            "M" -> DtcUrgency.MEDIUM
            "L" -> DtcUrgency.LOW
            else -> null
        }
        code to DtcInfo(description, urgency)
    }.toMap()

    private val CODE = Regex("[PCBU][0-9A-F]{4}")
}
