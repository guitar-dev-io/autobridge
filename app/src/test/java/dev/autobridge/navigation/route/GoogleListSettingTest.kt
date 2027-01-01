package dev.autobridge.navigation.route

import dev.autobridge.navigation.search.SearchMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleListSettingTest {
    @Test fun offUntilTheUserTurnsItOnAndOnlyInBothMode() {
        assertFalse(RouteConfig().googleList)
        assertFalse(RouteConfig().asksGoogleForList)
        assertTrue(RouteConfig(googleList = true).asksGoogleForList)
        assertFalse(RouteConfig(googleList = true, searchMode = SearchMode.OSM).asksGoogleForList)
        assertFalse(RouteConfig(googleList = true, searchMode = SearchMode.GOOGLE).asksGoogleForList)
    }
}
