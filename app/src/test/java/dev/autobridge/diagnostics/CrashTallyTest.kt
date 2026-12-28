package dev.autobridge.diagnostics

import org.junit.Assert.*
import org.junit.Test

class CrashTallyTest {
    private val owners = mapOf("map" to listOf("a.b.RouteMap", "org.maplibre."), "voice" to listOf("a.b.GuidanceVoice"))

    private fun error(vararg classes: String, cause: Throwable? = null) = RuntimeException("x", cause).apply {
        stackTrace = classes.map { StackTraceElement(it, "f", "F.kt", 1) }.toTypedArray()
    }

    @Test fun theCodeNearestTheFaultOwnsTheCrash() {
        assertEquals("map", CrashTally.owner(error("java.lang.String", "a.b.RouteMap\$step\$1", "a.b.GuidanceVoice"), owners))
        assertEquals("map", CrashTally.owner(error("org.maplibre.android.maps.Style", "a.b.Screen"), owners))
    }

    @Test fun theRootCauseIsReadFirst() {
        val wrapped = error("a.b.RouteMap", cause = error("a.b.GuidanceVoice"))
        assertEquals("voice", CrashTally.owner(wrapped, owners))
    }

    @Test fun aCrashElsewhereBelongsToNoFeature() = assertNull(CrashTally.owner(error("a.b.Radio"), owners))

    @Test fun onlyRepeatedCrashesCloseTogetherCount() {
        val one = CrashTally.record(emptyList(), 1_000)
        assertFalse(CrashTally.tooMany(one))
        assertTrue(CrashTally.tooMany(CrashTally.record(one, 60_000)))
        assertFalse(CrashTally.tooMany(CrashTally.record(one, 1_000 + CrashTally.WINDOW_MS + 1)))
        // A clock set back.
        assertFalse(CrashTally.tooMany(CrashTally.record(one, 10)))
    }

    /** The prefixes are text; a renamed class must not quietly lose its guard. */
    @Test fun everyOwnerNamesARealClass() {
        for (feature in FeatureGuard.Feature.entries) for (prefix in feature.owners) {
            val found = when {
                prefix.endsWith(".") -> true
                prefix.endsWith(".MotionS") -> listOf("moother", "ensors").all { exists(prefix + it) }
                else -> exists(prefix)
            }
            assertTrue(prefix, found)
        }
    }

    private fun exists(name: String) = javaClass.classLoader!!.getResource(name.replace('.', '/') + ".class") != null
}
