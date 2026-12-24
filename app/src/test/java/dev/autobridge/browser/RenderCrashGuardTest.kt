package dev.autobridge.browser

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RenderCrashGuardTest {
    private var now = 0L
    private val guard = RenderCrashGuard(maxReloads = 2, windowMs = 1_000L) { now }

    private fun crashAt(time: Long): Boolean {
        now = time
        return guard.allowReload()
    }

    @Test fun aPageThatKeepsCrashingStopsBeingReloaded() {
        assertTrue(crashAt(0))
        assertTrue(crashAt(100))
        assertFalse(crashAt(200))
        assertFalse(crashAt(300))
    }

    @Test fun crashesFarApartAreAlwaysReloaded() {
        repeat(10) { assertTrue(crashAt(it * 1_000L)) }
    }

    @Test fun onlyCrashesInsideTheWindowCount() {
        assertTrue(crashAt(0))
        assertTrue(crashAt(900))
        assertTrue("the first crash has aged out", crashAt(1_000))
        assertFalse(crashAt(1_100))
    }

    @Test fun aManualRetryThatCrashesAgainIsNotReloaded() {
        crashAt(0); crashAt(100)
        assertFalse(crashAt(200))
        assertFalse("the refused crash counts too", crashAt(1_050))
    }

    @Test fun reloadingIsAllowedAgainAfterAQuietWindow() {
        crashAt(0); crashAt(100)
        assertFalse(crashAt(200))
        assertTrue(crashAt(1_200))
    }

    @Test fun guardsAreIndependent() {
        repeat(3) { crashAt(0) }
        assertTrue(RenderCrashGuard(maxReloads = 2, windowMs = 1_000L) { now }.allowReload())
    }

    /**
     * One WebView with a plain client is enough for Android to kill the app when the shared render
     * process dies, so every client has to be a [CrashSafeWebViewClient].
     */
    @Test fun everyWebViewClientHandlesTheRendererDying() {
        val sources = File("src").listFiles().orEmpty()
            .filter { it.isDirectory && !it.name.contains("test", ignoreCase = true) }
            .flatMap { set -> set.walkTopDown().filter { it.extension == "kt" || it.extension == "java" } }
        assertTrue("sources not found from ${File(".").absolutePath}", sources.any { it.name == "CarWebRenderer.kt" })
        val plain = Regex("""\bWebViewClient\s*\(""")
        val offenders = sources
            .filter { it.name != "CrashSafeWebViewClient.kt" && plain.containsMatchIn(it.readText()) }
            .map { it.path }
        assertEquals(emptyList<String>(), offenders)
    }
}
