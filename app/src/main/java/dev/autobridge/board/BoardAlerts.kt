package dev.autobridge.board

import dev.autobridge.obd.Gauge
import dev.autobridge.obd.Zone

/**
 * What is wrong enough to take room on the board. Pure, so what raises the bar is tested on the JVM.
 * The bar is there only while there is something to say.
 */
object BoardAlerts {
    /** A tank at or below this share of full is low; profiles give the fuel gauge no zones. */
    const val LOW_FUEL_PERCENT = 12f

    /** Below this the engine is taken to be stopped. */
    private const val RUNNING_RPM = 400f
    private const val BANNER_DP = 48f

    /**
     * The gauges in trouble, most urgent first: temperatures, then the rest, then fuel. [reading]
     * is null for a value not read lately, and [zone] is the car profile's judgement of one.
     *
     * Road and engine speed are the driver's business, not warnings. Battery voltage counts only
     * with the engine running: a resting battery reads under the charging range and is fine.
     */
    fun gauges(all: List<Gauge>, reading: (Gauge) -> Float?, zone: (Gauge, Float) -> Zone): List<Gauge> {
        val running = (reading(Gauge.RPM) ?: 0f) >= RUNNING_RPM
        return all.filter { gauge ->
            val value = reading(gauge) ?: return@filter false
            when (gauge) {
                Gauge.SPEED, Gauge.RPM, Gauge.COMPASS -> false
                Gauge.FUEL_LEVEL -> value <= LOW_FUEL_PERCENT
                Gauge.BATTERY -> running && zone(gauge, value) == Zone.DANGER
                else -> zone(gauge, value) == Zone.DANGER
            }
        }.sortedBy {
            when (it) {
                Gauge.COOLANT, Gauge.ATF, Gauge.OIL_TEMP -> 0
                Gauge.FUEL_LEVEL -> 2
                else -> 1
            }
        }
    }

    /** The bar's place (null without one) and what is left of [area] for the widgets. */
    fun split(area: BoardRect, density: Float, shown: Boolean): Pair<BoardRect?, BoardRect> {
        if (!shown) return null to area
        val bottom = area.top + BANNER_DP * density
        return BoardRect(area.left, area.top, area.right, bottom) to area.copy(top = bottom)
    }
}

/** One warning as the bar words it. A null [gauge] is a maintenance item past due. */
data class BoardAlert(val text: String, val gauge: Gauge?)
