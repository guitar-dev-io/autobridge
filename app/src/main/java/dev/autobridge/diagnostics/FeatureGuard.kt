package dev.autobridge.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.core.content.edit
import dev.autobridge.BuildConfig
import dev.autobridge.R
import dev.autobridge.logging.StructuredLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Safe mode one feature at a time. An optional part of the navigation that crashes the app twice
 * within ten minutes is left out from then on, and the rest of the app starts as usual. It comes
 * back when the user turns it on again, or with an app update.
 */
object FeatureGuard {
    /** [owners]: class name prefixes whose code is this feature's alone. */
    enum class Feature(val label: Int, internal vararg val owners: String) {
        MAP(R.string.guard_map, "dev.autobridge.navigation.route.RouteMap", "dev.autobridge.navigation.route.MapPanelFeed",
            "dev.autobridge.navigation.route.VehicleMarkerIcon", "org.maplibre."),
        MOTION(R.string.guard_motion, "dev.autobridge.navigation.route.MotionS", "dev.autobridge.navigation.route.DeadReckoner"),
        FLOATING(R.string.guard_floating, "dev.autobridge.navigation.route.FloatingMap"),
        VOICE(R.string.guard_voice, "dev.autobridge.navigation.route.GuidanceVoice", "dev.autobridge.navigation.route.SpeechPlan"),
        ENERGY(R.string.guard_energy, "dev.autobridge.navigation.route.TripEnergy", "dev.autobridge.navigation.route.EnergyLearner"),
    }

    private const val TAG = "FeatureGuard"
    private const val PREFS = "autobridge_feature_guard"
    private const val VERSION = "version"
    private const val MAP_ALIVE = "map_alive"
    private const val EXITS_READ = "exits_read"
    private const val MOST_ERRORS = 3

    private val owners = Feature.entries.associateWith { it.owners.toList() }
    private val _paused = MutableStateFlow<Set<Feature>>(emptySet())

    /** The features left out because they kept crashing. */
    val paused: StateFlow<Set<Feature>> = _paused.asStateFlow()

    /** Caught failures since the process started; see [run]. */
    private val errors = HashMap<Feature, Int>()

    fun install(context: Context) {
        val prefs = prefs(context)
        if (prefs.getInt(VERSION, 0) != BuildConfig.VERSION_CODE) {
            prefs.edit {
                Feature.entries.forEach { remove(it.name) }
                putInt(VERSION, BuildConfig.VERSION_CODE)
            }
        }
        runCatching { readNativeCrashes(context, prefs) }
        _paused.value = Feature.entries.filter { CrashTally.tooMany(times(prefs, it)) }.toSet()
        if (_paused.value.isNotEmpty()) StructuredLog.w(TAG, "left out after repeated crashes: ${_paused.value.joinToString()}")
    }

    fun on(feature: Feature): Boolean = feature !in _paused.value && (errors[feature] ?: 0) < MOST_ERRORS

    /** Turns [feature] on again; two more crashes are needed to pause it a second time. */
    fun resume(context: Context, feature: Feature) {
        prefs(context).edit { remove(feature.name) }
        errors.remove(feature)
        _paused.value -= feature
    }

    /** Runs a piece of [feature] that the rest can do without. After a few failures it is not tried again until a restart. */
    fun <T> run(feature: Feature, block: () -> T): T? {
        if (!on(feature)) return null
        return try {
            block()
        } catch (error: Exception) {
            errors[feature] = (errors[feature] ?: 0) + 1
            StructuredLog.w(TAG, "$feature failed: ${error.javaClass.simpleName}: ${error.message}")
            null
        }
    }

    /** From the crash handler, as the process goes down: written through to disk before it returns. */
    internal fun crashed(context: Context, error: Throwable) {
        val feature = CrashTally.owner(error, owners) ?: return
        val prefs = prefs(context)
        prefs.edit(commit = true) { store(this, prefs, feature, System.currentTimeMillis()) }
    }

    /** Whether a live map is on screen, for the crashes in native code that no handler sees. */
    fun mapAlive(context: Context, alive: Boolean) = prefs(context).edit { putBoolean(MAP_ALIVE, alive) }

    /** The map engine is native: when it takes the process down, only the system's own record says so. */
    private fun readNativeCrashes(context: Context, prefs: SharedPreferences) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val since = prefs.getLong(EXITS_READ, System.currentTimeMillis())
        val mapWasUp = prefs.getBoolean(MAP_ALIVE, false)
        val crash = context.getSystemService(ActivityManager::class.java)
            ?.getHistoricalProcessExitReasons(null, 0, 4).orEmpty()
            .firstOrNull { it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE && it.timestamp > since }
        prefs.edit {
            if (crash != null) StructuredLog.w(TAG, "native crash before this start, map on screen: $mapWasUp")
            if (crash != null && mapWasUp) store(this, prefs, Feature.MAP, crash.timestamp)
            putBoolean(MAP_ALIVE, false)
            putLong(EXITS_READ, System.currentTimeMillis())
        }
    }

    private fun store(editor: SharedPreferences.Editor, prefs: SharedPreferences, feature: Feature, at: Long) {
        // Already paused: the count that paused it stays until the user resumes it.
        if (CrashTally.tooMany(times(prefs, feature))) return
        editor.putString(feature.name, CrashTally.record(times(prefs, feature), at).joinToString(","))
    }

    private fun times(prefs: SharedPreferences, feature: Feature): List<Long> =
        prefs.getString(feature.name, null)?.split(',')?.mapNotNull { it.toLongOrNull() }.orEmpty()

    /** For the shared report. */
    fun summary(): String = "paused features: " + _paused.value.joinToString().ifEmpty { "none" }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
