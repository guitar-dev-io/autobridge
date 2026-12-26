package dev.autobridge.board

import android.content.Context
import androidx.core.content.edit
import dev.autobridge.obd.Gauge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The board as saved, and its feature flag: off (the default), nothing on the car changes. */
object BoardStore {
    private const val PREFS = "autobridge_widget_board"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_BOARD = "board"
    private const val KEY_ALERTS = "alerts"

    private val _changes = MutableStateFlow(0)
    /** A new value each save, so a board on the car follows the phone at once. */
    val changes: StateFlow<Int> = _changes

    fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit { putBoolean(KEY_ENABLED, value) }
        _changes.value++
    }

    /** The warning bar over the board, on unless switched off. */
    fun alerts(context: Context): Boolean = prefs(context).getBoolean(KEY_ALERTS, true)

    fun setAlerts(context: Context, value: Boolean) {
        prefs(context).edit { putBoolean(KEY_ALERTS, value) }
        _changes.value++
    }

    fun read(context: Context): WidgetBoard = WidgetBoard.decode(prefs(context).getString(KEY_BOARD, null))

    /** Readings the board needs beyond the gauge pages', for [dev.autobridge.obd.ObdConnection]. */
    fun gauges(context: Context): Set<String> {
        if (!enabled(context)) return emptySet()
        val placed = read(context).widgets.filter { it.type == WidgetType.GAUGE }.map { it.param }
        // Oil temperature is the one warning not among the readings always asked for.
        return (if (alerts(context)) placed + Gauge.OIL_TEMP.id else placed).toSet()
    }

    fun save(context: Context, board: WidgetBoard) {
        prefs(context).edit { putString(KEY_BOARD, board.encode()) }
        _changes.value++
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
