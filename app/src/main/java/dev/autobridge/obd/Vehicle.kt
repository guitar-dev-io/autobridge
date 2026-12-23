package dev.autobridge.obd

import android.content.Context

/** The car being read: chosen by the person, or only its [make] when that came from the VIN. */
data class Vehicle(
    val make: String,
    val year: Int? = null,
    val model: String? = null,
    val engine: String? = null,
) {
    /** One line per field, so a name may hold any other character. */
    fun encode(): String = listOf(make, year?.toString().orEmpty(), model.orEmpty(), engine.orEmpty())
        .joinToString("\n") { it.replace('\n', ' ') }

    companion object {
        const val MAX_TEXT = 40

        fun decode(text: String?): Vehicle? {
            val f = text?.split('\n') ?: return null
            val make = f[0].trim().ifEmpty { return null }
            return Vehicle(make, f.getOrNull(1)?.toIntOrNull(), f.getOrNull(2)?.ifBlank { null }, f.getOrNull(3)?.ifBlank { null })
        }
    }
}

/**
 * The makes, models, years and engines to choose from. The list ships as `obd/vehicles.txt` and
 * comes from OBD2 Reader (MIT, see the README credits). It is not complete, so every step also
 * takes a typed name.
 */
class VehicleCatalog(private val models: List<Model>) {

    /** [redline] is approximate, in rpm; null when it is not known. */
    data class Engine(val name: String, val years: IntRange, val redline: Int?)
    data class Model(val make: String, val name: String, val years: IntRange, val engines: List<Engine>)

    val makes: List<String> = models.map { it.make }.distinct()

    /** Newest first. The years its models span, or every year for a make that is not listed. */
    fun years(make: String): List<Int> {
        val own = models.filter { it.make == make }
        val from = own.minOfOrNull { it.years.first } ?: FIRST_YEAR
        val to = own.maxOfOrNull { it.years.last } ?: models.maxOf { it.years.last }
        return (to downTo from).toList()
    }

    fun models(make: String, year: Int): List<String> =
        models.filter { it.make == make && year in it.years }.map { it.name }

    fun engines(make: String, year: Int, model: String): List<String> =
        models.firstOrNull { it.make == make && it.name == model }?.engines.orEmpty().filter { year in it.years }.map { it.name }

    fun redline(vehicle: Vehicle): Int? = models.firstOrNull { it.make == vehicle.make && it.name == vehicle.model }
        ?.engines?.firstOrNull { it.name == vehicle.engine && (vehicle.year == null || vehicle.year in it.years) }?.redline

    companion object {
        const val FIRST_YEAR = 1994
        private const val ASSET = "obd/vehicles.txt"

        @Volatile
        private var cache: VehicleCatalog? = null

        fun get(context: Context): VehicleCatalog = cache ?: parse(
            context.applicationContext.assets.open(ASSET).bufferedReader().use { it.readText() }
        ).also { cache = it }

        /** `make|model|years|engine,years,redline,fuel;...` lines; anything else is skipped. */
        fun parse(text: String): VehicleCatalog = VehicleCatalog(
            text.lineSequence().filter { !it.startsWith("#") }.mapNotNull { line ->
                val f = line.split('|')
                val years = f.getOrNull(2)?.let(::years) ?: return@mapNotNull null
                val engines = f.getOrNull(3).orEmpty().split(';').mapNotNull { part ->
                    val e = part.split(',')
                    Engine(e[0], e.getOrNull(1)?.let(::years) ?: return@mapNotNull null, e.getOrNull(2)?.toIntOrNull()?.takeIf { it > 0 })
                }
                Model(f[0], f[1], years, engines)
            }.toList()
        )

        internal fun years(text: String): IntRange? {
            val from = text.substringBefore('-').toIntOrNull() ?: return null
            return from..(text.substringAfter('-').toIntOrNull() ?: return null)
        }

        /** True when two names share one of their alternatives ("Jazz / Fit" and "Fit"). */
        fun sameModel(a: String, b: String): Boolean = names(a).any { it in names(b) }

        private fun names(text: String) = text.split(" / ").map { it.trim().lowercase() }
    }
}
