package dev.autobridge.navigation.route

/** When a turn is announced, and how its words are written for a speech engine. */
object SpeechPlan {
    enum class Stage { FAR, EARLY, NOW }

    private const val FAST_EARLY_M = 800.0
    /** Closer than this the far warning is left out: the one at [FAST_EARLY_M] is about to follow. */
    private const val FAR_LEAST_M = 1200.0

    /**
     * Sooner at speed: the same words need the same seconds to act on. A [fast] road is warned of at
     * 2 km, 800 m and the turn.
     */
    fun stage(distanceM: Double, speedMps: Double, fast: Boolean = speedMps > MapCamera.FAST_MPS): Stage? = when {
        distanceM <= (speedMps * 4).coerceIn(60.0, 150.0) -> Stage.NOW
        distanceM <= (if (fast) FAST_EARLY_M else (speedMps * 18).coerceIn(300.0, 800.0)) -> Stage.EARLY
        fast && distanceM > FAR_LEAST_M && distanceM <= MapCamera.FAST_M -> Stage.FAR
        else -> null
    }

    private val THAI = Regex("[\\u0E00-\\u0E7F]")
    private val LATIN = Regex("[A-Za-z]")

    // How map data shortens road names, against what is said.
    private val THAI_WORDS = listOf(
        Regex("(?<![\\u0E00-\\u0E7F])ถ\\.\\s*") to "ถนน",
        Regex("(?<![\\u0E00-\\u0E7F])ซ\\.\\s*") to "ซอย",
        Regex("(?<![\\u0E00-\\u0E7F])ทล\\.\\s*") to "ทางหลวงหมายเลข ",
        Regex("(?<![\\u0E00-\\u0E7F])ทช\\.\\s*") to "ทางหลวงชนบท "
    )
    private val ENGLISH_WORDS = listOf(
        "Rd" to "Road", "St" to "Street", "Ave" to "Avenue", "Hwy" to "Highway", "Expy" to "Expressway",
        "Blvd" to "Boulevard", "Dr" to "Drive", "Ln" to "Lane"
    ).map { (short, full) -> Regex("\\b$short\\b\\.?(?=\\s|$)") to full }

    /** [sign] with only the names [language]'s voice can read. */
    fun sign(sign: ExitSign?, language: String): ExitSign? = sign?.let { of ->
        fun said(names: List<String>) = names.mapNotNull { street(it, language) }
        ExitSign(of.number, said(of.toward), said(of.branch), said(of.name))
    }

    /**
     * [name] as [language] ("th" or "en") would say it, or null when that voice cannot read it: a
     * Thai name spelled out by an English voice is noise.
     */
    fun street(name: String?, language: String): String? {
        var said = name?.substringBefore(';')?.replace(Regex("\\s*[(\\[].*?[)\\]]"), "")?.trim().orEmpty()
        if (said.isEmpty()) return null
        if (language == "th") {
            THAI_WORDS.forEach { (short, full) -> said = short.replace(said, full) }
        } else if (THAI.containsMatchIn(said)) {
            // Map names often carry both: "Sukhumvit Road / ...".
            said = said.split('/', '|').map { it.trim() }.firstOrNull { LATIN.containsMatchIn(it) && !THAI.containsMatchIn(it) } ?: return null
        }
        ENGLISH_WORDS.forEach { (short, full) -> said = short.replace(said, full) }
        return said.trim()
    }
}
