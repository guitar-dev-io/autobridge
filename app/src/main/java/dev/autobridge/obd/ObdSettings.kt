package dev.autobridge.obd

import android.content.Context
import androidx.core.content.edit
import dev.autobridge.obd.profile.BuiltInProfiles
import dev.autobridge.obd.profile.VehicleProfile
import dev.autobridge.profile.ActiveCarProfile

/** The adapter the user picked, and the vehicle choices the gauges depend on. */
object ObdSettings {
    private const val FILE = "obd_gauges"

    data class Adapter(val address: String, val name: String)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun adapter(context: Context): Adapter? {
        val p = prefs(context)
        val address = p.getString("address", null) ?: return null
        return Adapter(address, p.getString("name", null) ?: address)
    }

    fun setAdapter(context: Context, adapter: Adapter?) = prefs(context).edit {
        if (adapter == null) remove("address").remove("name")
        else putString("address", adapter.address).putString("name", adapter.name)
    }

    /** The car and gauge set in use; see [GaugeCar] for how the car profile decides. */
    private fun choice(context: Context): GaugeCar.Choice {
        val p = prefs(context)
        fun saved(suffix: String) = GaugeCar.Choice(
            Vehicle.decode(p.getString("vehicle$suffix", null)),
            p.getString("profile$suffix", null)
        )
        val car = ActiveCarProfile.custom ?: return saved("")
        val own = if (p.contains("vehicle@${car.id}")) saved("@${car.id}") else null
        val named = if (own != null) null else runCatching { VehicleCatalog.get(context).find("${car.vehicle} ${car.name}") }.getOrNull()
        return GaugeCar.resolve(own, named, saved(""))
    }

    /** Saves for the car profile in use, or for every car when there is none. */
    private fun save(context: Context, vehicle: Vehicle?, profileId: String) {
        val id = ActiveCarProfile.custom?.id
        prefs(context).edit {
            // An empty car is still a choice for a profile: "not sure" must not bring another back.
            if (id != null) putString("vehicle@$id", vehicle?.encode().orEmpty()).putString("profile@$id", profileId)
            else {
                if (vehicle == null) remove("vehicle") else putString("vehicle", vehicle.encode())
                putString("profile", profileId)
            }
        }
        applyProfile(context)
    }

    /** Drops what was chosen for a car profile that is being deleted. */
    fun forgetCarProfile(context: Context, id: String) =
        prefs(context).edit { remove("vehicle@$id").remove("profile@$id") }

    /**
     * The vehicle profile in use. A value saved by an older version (the Ranger gearbox choice) is
     * carried over; with nothing saved the generic OBD-II profile applies, which reads only what
     * every car answers the same way.
     */
    fun profileId(context: Context): String {
        val choice = choice(context)
        choice.profileId?.takeIf { BuiltInProfiles.findResolved(it) != null }?.let { return it }
        return choice.vehicle?.let(BuiltInProfiles::idFor)
            ?: ProfileMigration.fromLegacy(prefs(context).getString("transmission", null))
    }

    fun profile(context: Context): VehicleProfile =
        BuiltInProfiles.findResolved(profileId(context))
            ?: checkNotNull(BuiltInProfiles.findResolved(BuiltInProfiles.GENERIC_ID))

    fun setProfileId(context: Context, id: String) = save(context, vehicle(context), id)

    /** Makes the gauges (names, units, zones) follow the saved profile; call before drawing them. */
    fun applyProfile(context: Context) {
        GaugeCatalog.profile = profile(context)
        GaugeCatalog.redline = vehicle(context)?.let { car ->
            runCatching { VehicleCatalog.get(context).redline(car) }.getOrNull()
        }
    }

    /** The car the person chose, or null when they have not. */
    fun vehicle(context: Context): Vehicle? = choice(context).vehicle

    /**
     * Saves the car. The gauge set moves only when the one that suits the car changes
     * ([GaugeCar.profileAfter]), so a set picked by hand survives an edit of, say, the engine.
     */
    fun setVehicle(context: Context, vehicle: Vehicle?) =
        save(context, vehicle, GaugeCar.profileAfter(vehicle(context), vehicle, profileId(context)))

    /**
     * Connect on its own when the car connects or the gauges screen opens. On unless switched off:
     * it only acts once an adapter has been chosen.
     */
    fun autoConnect(context: Context): Boolean = prefs(context).getBoolean("auto_connect", true)

    /** The protocol digit that worked last time with [address], so the next start can skip the search. */
    fun lastProtocol(context: Context, address: String): Char? =
        prefs(context).getString("protocol_$address", null)?.firstOrNull()

    fun setLastProtocol(context: Context, address: String, digit: Char) =
        prefs(context).edit { putString("protocol_$address", digit.toString()) }

    fun setAutoConnect(context: Context, value: Boolean) =
        prefs(context).edit { putBoolean("auto_connect", value) }

    /** Warn on the car screen when the car stores a new fault code. On unless switched off. */
    fun dtcAlerts(context: Context): Boolean = prefs(context).getBoolean("dtc_alerts", true)

    fun setDtcAlerts(context: Context, value: Boolean) =
        prefs(context).edit { putBoolean("dtc_alerts", value) }

    /** The stored codes the last answered check found, so only a new one is announced. */
    fun lastStoredDtcs(context: Context): Set<String> =
        prefs(context).getStringSet("dtc_last_stored", null)?.toSet() ?: emptySet()

    fun setLastStoredDtcs(context: Context, codes: Set<String>) =
        prefs(context).edit { putStringSet("dtc_last_stored", codes) }

    /** True for Fahrenheit and miles per hour instead of Celsius and km/h. */
    fun imperial(context: Context): Boolean = prefs(context).getBoolean("imperial", false)

    fun setImperial(context: Context, value: Boolean) =
        prefs(context).edit { putBoolean("imperial", value) }

    /** The pages the car shows, arranged on the phone. */
    fun pages(context: Context): List<GaugePage> =
        prefs(context).getString("pages", null)?.takeIf { it.isNotBlank() }?.let(GaugePages::decode)
            ?: GaugePages.defaults()

    fun setPages(context: Context, pages: List<GaugePage>) =
        prefs(context).edit { putString("pages", GaugePages.encode(pages)) }

    /** How the gauges are drawn (dial, tile, colours, text size). */
    fun style(context: Context): GaugeStyle = GaugeStyle.decode(prefs(context).getString("style", null))

    fun setStyle(context: Context, style: GaugeStyle) =
        prefs(context).edit { putString("style", style.encode()) }
}
