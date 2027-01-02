package dev.autobridge.car

import android.content.Context
import androidx.core.content.edit
import dev.autobridge.R
import dev.autobridge.library.HomeSection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Which six sections the car home's cards open, and in what order.
 *
 * There are always exactly six, each a different section: a card is a place that something is put
 * in, never added or removed, so the grid a driver has learnt keeps its shape. A section left out
 * is still in the car's More list, which does not depend on this choice.
 */
internal object HomeCards {
    val default: List<HomeSection> = listOf(
        HomeSection.STREAMING, HomeSection.TV, HomeSection.RADIO,
        HomeSection.MAP, HomeSection.YOUTUBE, HomeSection.YOUTUBE_MUSIC
    )

    /** What a card can be: everything the car home can open, but for the gauges, which it always shows. */
    val choices: List<HomeSection> =
        default + HomeSection.carSections.filterNot { it in default || it == HomeSection.GAUGES }

    private const val PREFS = "car_home_cards"
    private const val KEY = "cards_v2"
    /** Cards saved before the map had one; read through [migrate] until the choice is saved again. */
    private const val OLD_KEY = "cards"

    private val _changes = MutableStateFlow(0)
    /** A new value each time the choice is saved, so a home on screen follows the phone at once. */
    val changes: StateFlow<Int> = _changes

    fun read(context: Context): List<HomeSection> = prefs(context).let {
        decode(it.getString(KEY, null) ?: it.getString(OLD_KEY, null)?.let(::migrate))
    }

    /** An earlier choice, with the map in the web browser's place. Everything else stays where it was. */
    fun migrate(stored: String): String =
        stored.split(',').joinToString(",") { if (it == HomeSection.WEB.name) HomeSection.MAP.name else it }

    /** Puts [section] in place [slot]. */
    fun place(context: Context, slot: Int, section: HomeSection) =
        save(context, placed(read(context), slot, section).joinToString(",") { it.name })

    fun reset(context: Context) = save(context, null)

    /**
     * The section's name as the car says it. Quick launch is the user's own shortcuts on the car
     * and not the phone's app list, so it carries that screen's name, as it does in More.
     */
    fun title(context: Context, section: HomeSection): String =
        if (section == HomeSection.APPS) context.getString(R.string.car_quicklaunch_title) else section.title(context)

    /** "Card 2" for the place [slot], counted from 0. */
    fun placeName(context: Context, slot: Int): String {
        val number: Int = slot + 1
        return context.getString(R.string.car_home_card_place, number)
    }

    /** Said of a section already shown in the place [slot]: picking it swaps the two. */
    fun swapNote(context: Context, slot: Int): String {
        val number: Int = slot + 1
        return context.getString(R.string.car_home_card_swap, number)
    }

    /**
     * [cards] with [section] in place [slot]. One that is already on another card changes places
     * with the one here, so nothing appears twice and nothing is lost by moving it.
     */
    fun placed(cards: List<HomeSection>, slot: Int, section: HomeSection): List<HomeSection> {
        if (slot !in cards.indices) return cards
        val from = cards.indexOf(section)
        return cards.toMutableList().also {
            if (from >= 0) it[from] = cards[slot]
            it[slot] = section
        }
    }

    /**
     * The stored names as six sections. A name this version does not have, or one listed twice, is
     * skipped, and its place goes to a default card that is not shown yet.
     */
    fun decode(stored: String?): List<HomeSection> {
        val chosen = stored.orEmpty().split(',')
            .mapNotNull { name -> choices.firstOrNull { it.name == name } }
        return (chosen + default).distinct().take(default.size)
    }

    private fun save(context: Context, value: String?) {
        prefs(context).edit {
            remove(OLD_KEY)
            if (value == null) remove(KEY) else putString(KEY, value)
        }
        _changes.value++
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
