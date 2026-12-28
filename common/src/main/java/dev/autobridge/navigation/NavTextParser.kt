package dev.autobridge.navigation

/**
 * Reads navigation text in Thai and English into [NavInfo]. Pure Kotlin.
 *
 * Written for AutoBridge. It classifies every piece of text by what it is (distance, duration,
 * clock time, sentence) instead of trusting a fixed notification layout, which differs between
 * Android releases and Maps versions.
 */
object NavTextParser {
    private const val NUMBER = "\\d{1,3}(?:,\\d{3})+|\\d+(?:[.,]\\d+)?"

    /** Longest unit first, so "กม." is not read as "ม." and "miles" not as "mi". */
    private val UNITS: List<Pair<String, Double>> = listOf(
        "กิโลเมตร" to 1000.0, "กม\\." to 1000.0, "กม" to 1000.0, "kilometers?" to 1000.0, "km" to 1000.0,
        "เมตร" to 1.0, "ม\\." to 1.0, "meters?" to 1.0,
        "ไมล์" to 1609.344, "miles?" to 1609.344, "mi" to 1609.344,
        "ฟุต" to 0.3048, "feet" to 0.3048, "ft" to 0.3048,
        "หลา" to 0.9144, "yards?" to 0.9144, "yd" to 0.9144,
        "ม" to 1.0, "m" to 1.0
    )
    private val UNIT_PATTERN = UNITS.joinToString("|") { it.first }

    /** A unit must not run on into more letters: "5 min" is not five meters. */
    private val DISTANCE = Regex("(?<![\\d.,:])($NUMBER)\\s?($UNIT_PATTERN)(?![\\p{L}\\p{M}])", RegexOption.IGNORE_CASE)

    private val DAYS = Regex("(\\d+)\\s?(?:days?|วัน)", RegexOption.IGNORE_CASE)
    private val HOURS = Regex("(\\d+)\\s?(?:hours?|hrs?|hr|h(?![a-z])|ชั่วโมง|ชม\\.?)", RegexOption.IGNORE_CASE)
    private val MINUTES = Regex("(\\d+)\\s?(?:minutes?|mins?|min|นาที)", RegexOption.IGNORE_CASE)

    private val CLOCK = Regex("(?<![\\d.,])([01]?\\d|2[0-3])[:.]([0-5]\\d)(?![\\d])(\\s?(?:[AaPp]\\.?[Mm]\\.?|น\\.))?")

    /** A clock time written with a dot is only a time when something says so. */
    private val ETA_WORDS = listOf("eta", "arrive", "arrival", "ถึง", "น.", "am", "pm")

    private val SEPARATORS = Regex("\\s*[·•|∙⋅]\\s*|\\s+[-–—]\\s+|\\n")

    fun distance(text: String): NavDistance? = DISTANCE.find(text)?.let { match ->
        val number = match.groupValues[1]
        val value = if (number.matches(Regex("\\d{1,3}(,\\d{3})+"))) number.replace(",", "").toDouble()
        else number.replace(',', '.').toDouble()
        val unit = match.groupValues[2]
        val factor = UNITS.first { Regex(it.first, RegexOption.IGNORE_CASE).matches(unit) }.second
        NavDistance(value * factor, match.value.trim())
    }

    fun durationSeconds(text: String): Long? {
        val days = DAYS.find(text)?.groupValues?.get(1)?.toLong()
        val hours = HOURS.find(text)?.groupValues?.get(1)?.toLong()
        val minutes = MINUTES.find(text)?.groupValues?.get(1)?.toLong()
        if (days == null && hours == null && minutes == null) return null
        return (days ?: 0) * 86_400 + (hours ?: 0) * 3_600 + (minutes ?: 0) * 60
    }

    fun clockTime(text: String): String? {
        val match = CLOCK.find(text) ?: return null
        val dotted = match.value.contains('.') && !match.value.contains(':')
        if (dotted && ETA_WORDS.none { text.lowercase().contains(it) }) return null
        return match.value.trim()
    }

    /** What is left of [segment] once its numbers, units and filler words are taken out. */
    private fun residue(segment: String): String {
        var rest = segment
        for (pattern in listOf(DISTANCE, DAYS, HOURS, MINUTES, CLOCK)) rest = rest.replace(pattern, " ")
        return rest.replace(FILLER, " ").replace(Regex("[\\s,.()~:]+"), " ").trim()
    }

    private val FILLER = Regex(
        "\\b(eta|arrival|arrive|arriving|at|in|left|remaining|about|to go|drive)\\b|เวลาถึงโดยประมาณ|เวลาถึง|ถึงเวลา|ถึงเมื่อ|ไปถึง|ถึง|ประมาณ|เหลืออีก|เหลือ|อีก|น\\.",
        RegexOption.IGNORE_CASE
    )

    private val REROUTING = Regex("rerouting|re-routing|recalculating|กำลังเปลี่ยนเส้นทาง|กำลังคำนวณเส้นทาง|กำลังหาเส้นทางใหม่", RegexOption.IGNORE_CASE)
    private val ARRIVED = Regex(
        "you(?:'|’)?ve arrived|you have arrived|^arrived\\b|คุณมาถึง|คุณถึงจุดหมาย|คุณถึงปลายทาง|ถึงจุดหมายแล้ว|ถึงปลายทางแล้ว|มาถึงแล้ว",
        RegexOption.IGNORE_CASE
    )

    private val MANEUVERS: List<Pair<Regex, Maneuver>> = listOf(
        "roundabout|rotary|traffic circle|วงเวียน" to Maneuver.ROUNDABOUT,
        "u-?turn|กลับรถ|ยูเทิร์น" to Maneuver.UTURN,
        "slight(?:ly)? left|bear left|เลี้ยวซ้ายเล็กน้อย|เบี่ยงซ้าย|เบี่ยงไปทางซ้าย" to Maneuver.SLIGHT_LEFT,
        "slight(?:ly)? right|bear right|เลี้ยวขวาเล็กน้อย|เบี่ยงขวา|เบี่ยงไปทางขวา" to Maneuver.SLIGHT_RIGHT,
        "sharp left|หักเลี้ยวซ้าย|หักซ้าย" to Maneuver.SHARP_LEFT,
        "sharp right|หักเลี้ยวขวา|หักขวา" to Maneuver.SHARP_RIGHT,
        "keep left|stay left|ชิดซ้าย|ชิดทางซ้าย" to Maneuver.KEEP_LEFT,
        "keep right|stay right|ชิดขวา|ชิดทางขวา" to Maneuver.KEEP_RIGHT,
        "turn left|make a left|เลี้ยวซ้าย" to Maneuver.TURN_LEFT,
        "turn right|make a right|เลี้ยวขวา" to Maneuver.TURN_RIGHT,
        "take (?:the )?exit|take exit|ใช้ทางออก|ออกทางออก" to Maneuver.EXIT,
        "merge|เข้าร่วม|บรรจบ" to Maneuver.MERGE,
        "continue straight|go straight|continue on|continue onto|ตรงไป|ตรงต่อไป|ขับต่อไป|head toward|มุ่งหน้า|มุ่งสู่" to Maneuver.STRAIGHT,
        "destination|จุดหมาย|ปลายทาง" to Maneuver.DESTINATION
    ).map { Regex(it.first, RegexOption.IGNORE_CASE) to it.second }

    private val EXIT_NUMBER = Regex("(?:take the |the )?(\\d{1,2})(?:st|nd|rd|th) exit|ทางออกที่\\s?(\\d{1,2})", RegexOption.IGNORE_CASE)

    private val ROAD_AFTER = Regex(
        "(?:\\bonto\\b|\\btowards?\\b|\\bcontinue on\\b|\\bstay on\\b|\\bon\\b(?! the (?:left|right))|เข้าสู่|เข้าถนน|ไปยัง|ไปทาง|มุ่งหน้าสู่|มุ่งสู่|บน(?=\\s|ถนน|ทาง|ซอย))\\s*(.+)$",
        RegexOption.IGNORE_CASE
    )
    private val ROAD_NAMED = Regex("(?:ถนน|ซอย|ซ\\.|ถ\\.|ทางหลวง|สะพาน|แยก)\\s?.+$")

    /** The maneuver named earliest in [text]; the longer phrase wins at the same place. */
    fun maneuver(text: String): Maneuver? {
        // A roundabout sentence often also says "turn" or "exit": the roundabout is the maneuver.
        if (MANEUVERS.first().first.containsMatchIn(text)) return Maneuver.ROUNDABOUT
        return MANEUVERS.mapNotNull { (pattern, maneuver) -> pattern.find(text)?.let { it to maneuver } }
            // "destination" loses to a real maneuver wherever it is: "turn left to reach your destination".
            .sortedWith(compareBy({ it.second == Maneuver.DESTINATION }, { it.first.range.first }, { -it.first.value.length }))
            .firstOrNull()?.second
    }

    fun roundaboutExit(text: String): Int? = EXIT_NUMBER.find(text)
        ?.let { m -> m.groupValues[1].ifEmpty { m.groupValues[2] }.toIntOrNull() }

    fun roadName(instruction: String): String? {
        val found = ROAD_AFTER.find(instruction)?.groupValues?.get(1)
            ?: ROAD_NAMED.find(instruction)?.value
        return found?.trim()?.trimEnd('.', ',')?.takeIf { it.isNotEmpty() }
    }

    /**
     * [fields] are the notification's texts, most prominent first (title, text, then the rest).
     * Returns null when they hold no guidance, so an unrelated notification is never shown as a
     * turn.
     */
    fun parse(provider: NavProviderId, fields: List<String>): NavInfo? {
        val clean = fields.map { it.replace('\u00A0', ' ').replace('\u202F', ' ').replace("\u200E", "").replace("\u200F", "").trim() }
            .filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) return null

        if (clean.any { REROUTING.containsMatchIn(it) }) return NavInfo(provider, rerouting = true)

        var next: NavDistance? = null
        var remaining: NavDistance? = null
        var durationSec: Long? = null
        var durationText: String? = null
        var eta: String? = null
        val sentences = mutableListOf<String>()

        for (field in clean) {
            val segments = field.split(SEPARATORS).map { it.trim() }.filter { it.isNotEmpty() }
            // A field with a duration or an arrival time is the trip summary, so its distance is
            // what remains of the trip, not the way to the next turn.
            val summary = segments.any { residue(it).isEmpty() && (durationSeconds(it) != null || clockTime(it) != null) }
            for (segment in segments) {
                if (residue(segment).isNotEmpty()) {
                    // "In 300 m turn left": the distance leads the sentence.
                    val leading = distance(segment)?.takeIf { segment.removePrefix("In ").removePrefix("in ").startsWith(it.text) }
                    if (leading != null && next == null && !summary) next = leading
                    sentences += segment
                    continue
                }
                val time = clockTime(segment)
                if (time != null) {
                    if (eta == null) eta = time
                    continue
                }
                val seconds = durationSeconds(segment)
                if (seconds != null) {
                    if (durationSec == null) { durationSec = seconds; durationText = segment }
                    continue
                }
                val found = distance(segment) ?: continue
                if (summary) { if (remaining == null) remaining = found } else if (next == null) next = found
            }
        }

        val arrived = sentences.any { ARRIVED.containsMatchIn(it) }
        // The sentence that names a maneuver is the instruction; failing that, the first one.
        val instruction = (sentences.firstOrNull { maneuver(it) != null } ?: sentences.firstOrNull())
            ?.let { sentence -> distance(sentence)?.let { sentence.removePrefix("In ").removePrefix("in ").removePrefix(it.text) } ?: sentence }
            ?.trim(' ', ',', ':')?.takeIf { it.isNotEmpty() }
        val turn = instruction?.let(::maneuver)
        // With a distance to the turn and a bare name ("Sukhumvit Rd"), the name is the road.
        val road = instruction?.let { roadName(it) ?: it.takeIf { turn == null && next != null && !arrived } }

        val info = NavInfo(
            provider = provider,
            instruction = instruction,
            maneuver = turn,
            nextDistance = next.takeUnless { arrived },
            roadName = road,
            remainingDistance = remaining,
            remainingDurationSec = durationSec,
            remainingDurationText = durationText,
            etaText = eta,
            roundaboutExit = if (turn == Maneuver.ROUNDABOUT) instruction?.let(::roundaboutExit) else null,
            arrived = arrived
        )
        return info.takeIf { it.hasGuidance }
    }
}
