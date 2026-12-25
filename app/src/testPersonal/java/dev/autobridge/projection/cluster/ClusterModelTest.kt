package dev.autobridge.projection.cluster

import dev.autobridge.duoscreen.layout.DuoScreenPreset
import dev.autobridge.duoscreen.source.DuoPaneSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterModelTest {
    @Test fun `addresses as people type them`() {
        assertEquals(ClusterEndpoint("192.168.1.20", 5277), ClusterEndpoint.parse(" 192.168.1.20 "))
        assertEquals(ClusterEndpoint("phone.local", 6000), ClusterEndpoint.parse("phone.local:6000"))
        assertEquals(ClusterEndpoint("fe80::1", 5277), ClusterEndpoint.parse("fe80::1"))
        assertEquals(ClusterEndpoint("fe80::1", 7000), ClusterEndpoint.parse("[fe80::1]:7000"))
        for (bad in listOf("", ":5277", "host:", "host:0", "host:70000", "host:x", "http://host", "a b")) assertNull(bad, ClusterEndpoint.parse(bad))
    }

    @Test fun `turning the phone keeps an arrangement that fits`() {
        for (preset in DuoScreenPreset.entries) for (portrait in listOf(true, false)) {
            val turned = ClusterDisplayMode.turned(preset, portrait)
            assertEquals("settled after one turn", turned, ClusterDisplayMode.turned(turned, portrait))
            val columns = turned in setOf(DuoScreenPreset.EVEN_COLUMNS, DuoScreenPreset.WIDE_LEFT, DuoScreenPreset.WIDE_RIGHT)
            if (preset != DuoScreenPreset.PICTURE_IN_PICTURE) assertEquals(!portrait, columns)
        }
    }

    @Test fun `every mode shows the projected map, and only the app one needs privileges`() {
        for (mode in ClusterDisplayMode.entries) {
            assertTrue(ClusterPanes.MAP in listOf(mode.first, mode.second))
            assertTrue(DuoPaneSources.isSource(mode.first))
            assertEquals(mode == ClusterDisplayMode.MAP_APP, mode.needsPrivileges)
        }
    }

    @Test fun `what the user has to fix is not retried over and over`() {
        val user = setOf(
            ClusterState.Problem.NO_IDENTITY, ClusterState.Problem.IDENTITY_EXPIRED, ClusterState.Problem.IDENTITY_REJECTED,
            ClusterState.Problem.NO_ADDRESS, ClusterState.Problem.NO_ANDROID_AUTO, ClusterState.Problem.VERSION_REFUSED,
            ClusterState.Problem.PHONE_CLOSED,
        )
        assertEquals(user, ClusterState.Problem.entries.filterNot { it.passes }.toSet())
        assertFalse(ClusterState(ClusterState.Phase.RETRYING, ClusterState.Problem.LINK_LOST).unsupported)
        assertTrue(ClusterState(ClusterState.Phase.LIVE, clusterRefused = true).unsupported)
    }
}
