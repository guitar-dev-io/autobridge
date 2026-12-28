package dev.autobridge.navigation.provider

import dev.autobridge.navigation.route.Destination
import dev.autobridge.navigation.route.GeoPoint
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class MapsProviderTest {
    private val ready = ProviderFacts(installed = true, opensLinks = true)

    @Test
    fun statusNamesTheFirstThingInTheWay() {
        assertEquals(ProviderStatus.AVAILABLE, ProviderRules.status(ready))
        assertEquals(ProviderStatus.RUNNING, ProviderRules.status(ready.copy(running = true)))
        assertEquals(ProviderStatus.ERROR, ProviderRules.status(ready.copy(paused = true, running = true)))
        assertEquals(ProviderStatus.ERROR, ProviderRules.status(ready.copy(opensLinks = false)))
        assertEquals(ProviderStatus.NOT_INSTALLED, ProviderRules.status(ready.copy(installed = false, paused = true)))
    }

    @Test
    fun anythingNotReadyGoesToAutoBridge() {
        ProviderStatus.entries.forEach {
            assertEquals(if (it.usable) MapsProvider.GOOGLE_MAPS else MapsProvider.AUTOBRIDGE,
                ProviderRules.effective(MapsProvider.GOOGLE_MAPS) { _ -> it })
            assertEquals(MapsProvider.AUTOBRIDGE, ProviderRules.effective(MapsProvider.AUTOBRIDGE) { _ -> it })
        }
    }

    @Test
    fun linksKeepThePointWhateverTheLocale() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val to = Destination(GeoPoint(13.7563, 100.5018), "Bangkok")
            assertEquals("google.navigation:q=13.756300,100.501800", HandoffLink.of(to))
            assertEquals(
                "https://www.google.com/maps/dir/?api=1&destination=13.756300%2C100.501800" +
                    "&waypoints=13.500000%2C100.250000%7C13.600000%2C100.300000&travelmode=driving&dir_action=navigate",
                HandoffLink.of(to, listOf(Destination(GeoPoint(13.5, 100.25), "a"), Destination(GeoPoint(13.6, 100.3), "b")))
            )
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test
    fun aQuickReturnIsAFailureAndALateOneIsNot() {
        val crashed = HandoffWatch(0)
        crashed.onPaused()
        assertEquals(HandoffWatch.Result.WAITING, crashed.tick(3_000))
        assertEquals(HandoffWatch.Result.FAILED, crashed.onResumed())
        assertEquals(HandoffWatch.Result.FAILED, crashed.tick(60_000))

        val stayed = HandoffWatch(0)
        stayed.onPaused()
        assertEquals(HandoffWatch.Result.OPENED, stayed.tick(HandoffWatch.SETTLE_MS))
        assertEquals(HandoffWatch.Result.OPENED, stayed.onResumed())
    }

    @Test
    fun neverComingInFrontIsAFailure() {
        val watch = HandoffWatch(1_000)
        assertEquals(HandoffWatch.Result.WAITING, watch.onResumed())
        assertEquals(HandoffWatch.Result.WAITING, watch.tick(4_999))
        assertEquals(HandoffWatch.Result.FAILED, watch.tick(5_000))
    }
}
