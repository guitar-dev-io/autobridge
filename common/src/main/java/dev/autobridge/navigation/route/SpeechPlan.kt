package dev.autobridge.navigation.route

/** When a turn is announced, and how its words are written for a speech engine. */
object SpeechPlan {
    enum class Stage { EARLY, NOW }

    /** Sooner at speed: the same words need the same seconds to act on. */
    fun stage(distanceM: Double, speedMps: Double): Stage? = when {
        distanceM <= (speedMps * 4).coerceIn(60.0, 150.0) -> Stage.NOW
        distanceM <= (speedMps * 18).coerceIn(300.0, 800.0) -> Stage.EARLY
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
