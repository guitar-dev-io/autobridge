package dev.autobridge.obd

import java.text.Normalizer

/**
 * The steps of choosing a car and what each answer does to the car being put together. Nothing here
 * is saved: the screen saves once, when the last step is answered or one is left open, so closing a
 * step half way keeps the car chosen before.
 */
object VehiclePicker {
    enum class Step { MAKE, YEAR, MODEL, ENGINE }

    /** Lists longer than this get a search box. */
    const val SEARCH_FROM = 11

    /** The same answer keeps what came after it; another one asks the later steps again. */
    fun withMake(draft: Vehicle?, make: String): Vehicle = if (draft?.make == make) draft else Vehicle(make)

    fun withYear(draft: Vehicle, year: Int): Vehicle =
        if (draft.year == year) draft else draft.copy(year = year, model = null, engine = null)

    fun withModel(draft: Vehicle, model: String): Vehicle =
        if (draft.model == model) draft else draft.copy(model = model, engine = null)

    /** [draft] with [step] and everything after it left open; null when that is the make. */
    fun leftOpen(draft: Vehicle?, step: Step): Vehicle? = when (step) {
        Step.MAKE -> null
        Step.YEAR -> draft?.copy(year = null, model = null, engine = null)
        Step.MODEL -> draft?.copy(model = null, engine = null)
        Step.ENGINE -> draft?.copy(engine = null)
    }

    /**
     * The [options] holding every word of [query], in their own order. Case, accents, spaces and
     * punctuation do not count: "dmax" finds "D-Max" and "citroen" finds "Citroën".
     */
    fun search(options: List<String>, query: String): List<String> {
        val words = query.split(Regex("\\s+")).map(::plain).filter { it.isNotEmpty() }
        return options.filter { option -> plain(option).let { text -> words.all { it in text } } }
    }

    private val ACCENTS = Regex("[\\u0300-\\u036f]")
    private val PUNCTUATION = Regex("[\\p{P}\\p{Z}\\s]")

    private fun plain(text: String) =
        Normalizer.normalize(text, Normalizer.Form.NFD).replace(ACCENTS, "").replace(PUNCTUATION, "").lowercase()
}
