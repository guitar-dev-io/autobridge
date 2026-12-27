package dev.autobridge.navigation.offline

import dev.autobridge.navigation.route.GeoPoint
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

/** Valhalla's finest grid of road tiles: squares of a quarter degree, numbered from the south-west. */
object TileGrid {
    const val LEVEL = 2
    private const val SIZE = 0.25
    private const val COLUMNS = 1440
    private const val ROWS = 720

    fun tile(point: GeoPoint): Int {
        val column = floor((point.lon + 180) / SIZE).toInt().coerceIn(0, COLUMNS - 1)
        val row = floor((point.lat + 90) / SIZE).toInt().coerceIn(0, ROWS - 1)
        return row * COLUMNS + column
    }

    /** The tiles a straight line from [a] to [b] passes. */
    fun between(a: GeoPoint, b: GeoPoint): Set<Int> {
        // Four samples to a tile's side: a corner clipped by less does not matter.
        val steps = ceil(max(abs(a.lat - b.lat), abs(a.lon - b.lon)) / SIZE * 4).toInt().coerceAtLeast(1)
        return (0..steps).mapTo(LinkedHashSet()) { i ->
            val t = i.toDouble() / steps
            tile(GeoPoint(a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t))
        }
    }

    /** `2/000/762/485.gph` to the number 762485; null for other levels and other files. */
    fun fromPath(path: String): Int? =
        path.takeIf { it.startsWith("$LEVEL/") }?.removeSuffix(".gph")?.drop(2)?.replace("/", "")?.toIntOrNull()
}
