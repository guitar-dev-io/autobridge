package dev.autobridge.navigation.route

/** What fills up: the car reports one or the other, or both when it is a plug-in hybrid. */
enum class EnergyKind { BATTERY, FUEL }

/** What is left of the tank or battery on arrival, and what the forecast rests on. */
data class ArrivalEnergy(val percent: Int, val source: Source) {
    enum class Source { LEARNED, CAR }

    val low get() = percent < LOW_PERCENT

    companion object {
        const val LOW_PERCENT = 10

        /**
         * Null when there is nothing real to work it out from. What this car was seen to use comes
         * first, at the speed of the way ahead, then what the car's own remaining range implies.
         */
        fun forecast(levelPercent: Float?, remainingM: Double, remainingSec: Double, learned: EnergyLearner?, rangeKm: Float?): ArrivalEnergy? {
            val level = levelPercent?.takeIf { it in 0f..100f } ?: return null
            val km = remainingM / 1000
            val speed = if (remainingSec > 0) remainingM / remainingSec else 0.0
            learned?.percentPerKm(speed)?.let { return ArrivalEnergy(left(level, km * it), Source.LEARNED) }
            val range = rangeKm?.takeIf { it >= MIN_RANGE_KM && level >= 5f } ?: return null
            return ArrivalEnergy(left(level, km * level / range), Source.CAR)
        }

        private const val MIN_RANGE_KM = 10f
        private fun left(level: Float, used: Double) = Math.floor(level - used).toInt().coerceAtLeast(0)
    }
}

/**
 * Learns how much of its battery or tank this car uses per kilometre, overall and by speed, from
 * nothing but the level it reports and the distance driven. Says nothing until it has seen enough.
 */
class EnergyLearner(saved: String? = null) {
    private class Sum(var km: Double = 0.0, var percent: Double = 0.0)

    /** The last one is every speed together. */
    private val sums = Array(BANDS.size + 1) { Sum() }
    private var startLevel: Float? = null
    private val driven = DoubleArray(BANDS.size)

    init {
        saved?.split(';')?.takeIf { it.size == sums.size }?.forEachIndexed { i, pair ->
            val km = pair.substringBefore(',').toDoubleOrNull()
            val percent = pair.substringAfter(',').toDoubleOrNull()
            if (km != null && percent != null && km >= 0 && percent >= 0) sums[i] = Sum(km, percent)
        }
    }

    fun encode() = sums.joinToString(";") { "%.2f,%.2f".format(java.util.Locale.US, it.km, it.percent) }

    fun drove(meters: Double, speedMps: Double) {
        if (startLevel != null && meters > 0) driven[band(speedMps)] += meters / 1000
    }

    /** The level now. True when something was learned, so it is worth saving. */
    fun level(percent: Float): Boolean {
        val start = startLevel
        if (start == null || percent > start + 0.5f) {
            // The first reading, or it was charged or filled up on the way.
            begin(percent)
            return false
        }
        val used = (start - percent).toDouble()
        // Levels come in whole percents at best; a smaller step says too little.
        if (used < STEP_PERCENT) return false
        val km = driven.sum()
        val sane = km >= 1 && used / km <= MOST_PERCENT_PER_KM
        if (sane) {
            add(sums.last(), km, used)
            val most = driven.indices.maxBy { driven[it] }
            if (driven[most] >= km * 0.7) add(sums[most], km, used)
        }
        begin(percent)
        return sane
    }

    /** Percent used per kilometre around [speedMps], or overall while that speed is little known; null before either. */
    fun percentPerKm(speedMps: Double): Double? = rate(sums[band(speedMps)], 15.0) ?: rate(sums.last(), 25.0)

    /** Kilometres that [levelPercent] lasts in each speed band, null where not yet known. */
    fun rangeBySpeed(levelPercent: Float): List<Pair<IntRange, Double?>> =
        BANDS.mapIndexed { i, band -> band to rate(sums[i], 15.0)?.let { levelPercent / it } }

    private fun begin(percent: Float) {
        startLevel = percent
        driven.fill(0.0)
    }

    private fun add(sum: Sum, km: Double, percent: Double) {
        sum.km += km
        sum.percent += percent
        // Halved now and then, so that a new season or load counts for more than last year's.
        if (sum.km > 600) {
            sum.km /= 2
            sum.percent /= 2
        }
    }

    private fun rate(sum: Sum, enoughKm: Double) = if (sum.km >= enoughKm && sum.percent >= 4) sum.percent / sum.km else null

    private fun band(speedMps: Double) = BANDS.indexOfFirst { speedMps * 3.6 < it.last }.let { if (it < 0) BANDS.lastIndex else it }

    private companion object {
        /** km/h */
        val BANDS = listOf(0..40, 40..70, 70..100, 100..160)
        const val STEP_PERCENT = 2.0
        /** More than this is a leak or a wrong reading, not driving. */
        const val MOST_PERCENT_PER_KM = 3.0
    }
}
