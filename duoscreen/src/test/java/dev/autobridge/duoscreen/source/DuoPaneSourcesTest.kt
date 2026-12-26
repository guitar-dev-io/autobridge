package dev.autobridge.duoscreen.source

import android.graphics.drawable.Drawable
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DuoPaneSourcesTest {
    private class Fake(override val id: String) : DuoPaneSource {
        override fun label() = id
        override fun icon(): Drawable? = null
        override fun open(host: DuoPaneHost): DuoPaneSource.Session? = null
    }

    @After fun reset() {
        DuoPaneSources.available = { emptyList() }
    }

    @Test fun `an app is never taken for a source, whatever is registered`() {
        DuoPaneSources.available = { listOf(Fake("com.google.android.apps.maps")) }
        assertFalse(DuoPaneSources.isSource("com.google.android.apps.maps"))
        assertFalse(DuoPaneSources.isSource("dev.autobridge"))
        assertFalse(DuoPaneSources.isSource(null))
        assertNull(DuoPaneSources.find("com.google.android.apps.maps"))
    }

    @Test fun `a stored source stays one after the feature is switched off`() {
        val map = Fake(DuoPaneSources.idOf("live-map"))
        DuoPaneSources.available = { listOf(map) }
        assertEquals(map, DuoPaneSources.find(map.id))
        DuoPaneSources.available = { emptyList() }
        assertTrue(DuoPaneSources.isSource(map.id))
        assertNull(DuoPaneSources.find(map.id))
    }
}
