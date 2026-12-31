package dev.autobridge.navigation.search

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** What OpenStreetMap knows of a place beyond its address. [hours] is in its own notation, see [OpeningHours]. */
data class PlaceDetails(val hours: String? = null, val phone: String? = null, val website: String? = null) {
    val isEmpty get() = hours == null && phone == null && website == null

    companion object {
        /** From a Nominatim lookup with `extratags`. Anybody can edit these: only a web address is let through as one. */
        fun parse(body: String): PlaceDetails? = try {
            JSONArray(body).optJSONObject(0)?.let { of(it.optJSONObject("extratags") ?: JSONObject()) }
        } catch (error: JSONException) {
            null
        }

        private fun of(tags: JSONObject): PlaceDetails {
            fun first(vararg names: String) = names.firstNotNullOfOrNull { name ->
                tags.optString(name).substringBefore(';').trim().takeIf { it.isNotEmpty() }
            }
            val site = first("website", "contact:website", "url")
                ?.let { if ("://" in it) it else "https://$it" }
                ?.takeIf { it.startsWith("https://", true) || it.startsWith("http://", true) }
            val phone = first("phone", "contact:phone", "mobile", "contact:mobile")?.takeIf { text -> text.count(Char::isDigit) >= 3 }
            return PlaceDetails(tags.optString("opening_hours").trim().takeIf { it.isNotEmpty() }, phone, site)
        }
    }
}

/**
 * The common part of OpenStreetMap's opening hours: "Mo-Fr 08:00-17:00; Sa,Su 10:00-22:00; PH off".
 * Anything rarer (months, sunrise, weeks) is shown as it is written, without a guess at open or closed.
 */
object OpeningHours {
    private val DAYS = listOf("Mo", "Tu", "We", "Th", "Fr", "Sa", "Su")
    private const val DAY = 24 * 60
    private val TIME = Regex("""(\d{1,2}):(\d{2})\s*-\s*(\d{1,2}):(\d{2})""")
    private val WORD = Regex("""\b(Mo|Tu|We|Th|Fr|Sa|Su|PH|off|closed)\b""")

    /** Whether it is open on [day] (Monday is 0) at [minute] of it; null when that cannot be told. */
    fun isOpen(text: String, day: Int, minute: Int): Boolean? {
        if (text.trim() == "24/7") return true
        val week = week(text) ?: return null
        return week[day].any { minute in it } || week[(day + 6) % 7].any { minute + DAY in it }
    }

    /** [text] with its days and words in the user's language. */
    fun readable(text: String, words: Map<String, String>): String =
        WORD.replace(text) { words[if (it.value == "closed") "off" else it.value] ?: it.value }.replace("; ", ";").replace(";", "\n")

    /** The minutes it is open, for each day; those past midnight run on beyond the day's end. */
    private fun week(text: String): List<List<IntRange>>? {
        val week = MutableList(7) { emptyList<IntRange>() }
        for (rule in text.split(';').map { it.trim() }.filter { it.isNotEmpty() }) {
            val at = rule.indexOfFirst { it.isDigit() }.let { if (it >= 0) it else Regex("""\b(off|closed)\b""").find(rule)?.range?.first ?: return null }
            val named = rule.substring(0, at).trim().trimEnd(':')
            if (named == "PH") continue
            val days = if (named.isEmpty()) DAYS.indices.toList() else days(named) ?: return null
            val hours = hours(rule.substring(at).trim()) ?: return null
            days.forEach { week[it] = hours }
        }
        return week
    }

    private fun days(text: String): List<Int>? = text.split(',').map { it.trim() }.filter { it != "PH" }.flatMap { part ->
        val ends = part.split('-').map { DAYS.indexOf(it.trim()) }
        if (ends.size > 2 || ends.any { it < 0 }) return null
        (0..(ends.last() - ends.first() + 7) % 7).map { (ends.first() + it) % 7 }
    }

    private fun hours(text: String): List<IntRange>? {
        if (text == "off" || text == "closed") return emptyList()
        return text.split(',').map { part ->
            val (h1, m1, h2, m2) = (TIME.matchEntire(part.trim()) ?: return null).groupValues.drop(1).map { it.toInt() }
            val from = h1 * 60 + m1
            val to = (h2 * 60 + m2).let { if (it <= from) it + DAY else it }
            from until to
        }
    }
}
