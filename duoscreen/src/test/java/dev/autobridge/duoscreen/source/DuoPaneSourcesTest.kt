package dev.autobridge.duoscreen.source

import android.view.Surface
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DuoPaneSourcesTest {
    private class Nothing : DuoPaneSource {
        override val label = "nothing"
        override fun attach(surface: Surface, width: Int, height: Int, dpi: Int, host: DuoPaneSource.Host) {}
        override fun detach() {}
    }

    @Test fun `a package is never taken for a source`() {
        for (name in listOf(null, "", "com.google.android.apps.maps", "autobridge.source")) assertFalse(DuoPaneSources.isSource(name))
        assertTrue(DuoPaneSources.isSource(DuoPaneSources.PREFIX + "x"))
        assertThrows(IllegalArgumentException::class.java) { DuoPaneSources.register("com.example") { Nothing() } }
    }

    @Test fun `only what is registered can be opened`() {
        val id = DuoPaneSources.PREFIX + "test"
        assertNull(DuoPaneSources.create(id))
        DuoPaneSources.register(id) { Nothing() }
        assertNotNull(DuoPaneSources.create(id))
        DuoPaneSources.unregister(id)
        assertNull(DuoPaneSources.create(id))
    }
}
