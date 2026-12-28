package dev.autobridge.navigation.route

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** A WGS84 position. */
data class GeoPoint(val lat: Double, val lon: Double) {
    val isValid: Boolean get() = lat in -90.0..90.0 && lon in -180.0..180.0
}

object Geo {
    private const val EARTH_M = 6_371_000.0

    fun distance(a: GeoPoint, b: GeoPoint): Double {
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLon = Math.toRadians(b.lon - a.lon)
        val h = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * EARTH_M * asin(min(1.0, sqrt(h)))
    }

    /** Degrees clockwise from north, 0..360. */
    fun bearing(a: GeoPoint, b: GeoPoint): Double {
        val lat1 = Math.toRadians(a.lat)
        val lat2 = Math.toRadians(b.lat)
        val dLon = Math.toRadians(b.lon - a.lon)
        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    /** [from] moved [meters] towards [bearingDeg]. Flat, so for short steps only. */
    fun move(from: GeoPoint, bearingDeg: Double, meters: Double): GeoPoint {
        val angle = Math.toRadians(bearingDeg)
        val degrees = Math.toDegrees(meters / EARTH_M)
        return GeoPoint(from.lat + degrees * cos(angle), from.lon + degrees * sin(angle) / cos(Math.toRadians(from.lat)))
    }

    /** Degrees in 0 until 360. */
    fun wrap(degrees: Double): Double = ((degrees % 360) + 360) % 360

    /** The shorter way round from one bearing to another, -180..180, clockwise positive. */
    fun turn(from: Double, to: Double): Double = wrap(to - from + 180) - 180

    /** The closest point to [p] on the segment [a]-[b], and how far along it (0..1) that is. */
    fun project(p: GeoPoint, a: GeoPoint, b: GeoPoint): Pair<GeoPoint, Double> {
        // A flat approximation is exact enough over one road segment.
        val scale = cos(Math.toRadians(a.lat))
        val bx = (b.lon - a.lon) * scale
        val by = b.lat - a.lat
        val px = (p.lon - a.lon) * scale
        val py = p.lat - a.lat
        val length = bx * bx + by * by
        val t = if (length == 0.0) 0.0 else ((px * bx + py * by) / length).coerceIn(0.0, 1.0)
        return GeoPoint(a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t) to t
    }

    /** The other way round from [decodePolyline]. */
    fun encodePolyline(points: List<GeoPoint>, precision: Int = 6): String {
        val factor = Math.pow(10.0, precision.toDouble())
        val out = StringBuilder()
        fun value(v: Long) {
            var left = if (v < 0) (v shl 1).inv() else v shl 1
            while (left >= 0x20) {
                out.append(((0x20L or (left and 0x1f)) + 63).toInt().toChar())
                left = left shr 5
            }
            out.append((left + 63).toInt().toChar())
        }
        var lat = 0L
        var lon = 0L
        for (p in points) {
            val nextLat = Math.round(p.lat * factor)
            val nextLon = Math.round(p.lon * factor)
            value(nextLat - lat)
            value(nextLon - lon)
            lat = nextLat
            lon = nextLon
        }
        return out.toString()
    }

    /** Decodes an encoded polyline; Valhalla uses six decimal digits. */
    fun decodePolyline(encoded: String, precision: Int = 6): List<GeoPoint> {
        val factor = Math.pow(10.0, precision.toDouble())
        val points = ArrayList<GeoPoint>(encoded.length / 4)
        var index = 0
        var lat = 0L
        var lon = 0L
        fun next(): Long {
            var shift = 0
            var result = 0L
            do {
                require(index < encoded.length && shift < 60) { "truncated polyline" }
                val b = encoded[index++].code - 63
                require(b in 0..63) { "bad polyline character" }
                result = result or ((b and 0x1f).toLong() shl shift)
                shift += 5
            } while (b >= 0x20)
            return if (result and 1L != 0L) (result shr 1).inv() else result shr 1
        }
        while (index < encoded.length) {
            lat += next()
            lon += next()
            points.add(GeoPoint(lat / factor, lon / factor))
        }
        return points
    }
}
