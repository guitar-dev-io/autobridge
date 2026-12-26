package dev.autobridge.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class NavigationTrackerTest {
    private val turn = NavInfo(NavProviderId.GOOGLE_MAPS, maneuver = Maneuver.TURN_LEFT)

    private fun connected() = NavigationTracker().apply { onConnected(0) }

    @Test fun lifecycle() {
        val t = connected()
        assertEquals(NavStatus.NO_NAVIGATION, t.state.value.status)
        t.onNotification("k", null, 1)
        assertEquals(NavStatus.WAITING, t.state.value.status)
        t.onNotification("k", turn, 2)
        assertEquals(NavStatus.ACTIVE, t.state.value.status)
        t.onRemoved("other", 3)
        assertEquals(NavStatus.ACTIVE, t.state.value.status)
        t.onRemoved("k", 4)
        assertEquals(NavStatus.ENDED, t.state.value.status)
        assertNull(t.state.value.info)
        t.tick(4 + NavigationTracker.ENDED_FOR_MS)
        assertEquals(NavStatus.NO_NAVIGATION, t.state.value.status)
        assertNull(t.nextDeadlineMs())
    }

    @Test fun duplicatesDoNotEmitButPushTheExpiryBack() {
        val t = connected()
        t.onNotification("k", turn, 1)
        val first = t.state.value
        t.onNotification("k", turn.copy(), 60_000)
        assertSame(first, t.state.value)
        assertEquals(60_000 + NavigationTracker.STALE_AFTER_MS, t.nextDeadlineMs())
    }

    @Test fun staleGuidanceIsDroppedAndRecovers() {
        val t = connected()
        t.onNotification("k", turn, 0)
        t.tick(NavigationTracker.STALE_AFTER_MS)
        assertEquals(NavStatus.STALE, t.state.value.status)
        assertNull(t.state.value.info)
        t.onNotification("k", turn, NavigationTracker.STALE_AFTER_MS + 1)
        assertEquals(NavStatus.ACTIVE, t.state.value.status)
    }

    @Test fun revokedPermissionAndLostListenerClearGuidance() {
        val t = connected()
        t.onNotification("k", turn, 1)
        t.onDisconnected(2)
        assertEquals(NavStatus.PROVIDER_UNAVAILABLE, t.state.value.status)
        assertNull(t.state.value.info)
        t.onAccess(permissionGranted = false, providerInstalled = true, now = 3)
        assertEquals(NavStatus.PERMISSION_REQUIRED, t.state.value.status)
    }

    @Test fun beforeTheListenerConnects() {
        assertEquals(NavStatus.WAITING, NavigationTracker().state.value.status)
    }
}
