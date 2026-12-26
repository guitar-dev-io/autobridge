package dev.autobridge.duoscreen.render

import dev.autobridge.duoscreen.layout.DuoScreenLayout.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContentFitTest {
    @Test fun `a tall phone window is centred between side bars`() {
        val fitted = ContentFit.inside(1080, 2400, Rect(100, 0, 600, 480))
        assertEquals(480, fitted.height)
        assertEquals(216, fitted.width)
        assertEquals(100 + (600 - 216) / 2, fitted.left)
        assertEquals(0, fitted.top)
    }

    @Test fun `a wide window is centred between bars above and below`() {
        val fitted = ContentFit.inside(2400, 1080, Rect(0, 40, 480, 480))
        assertEquals(480, fitted.width)
        assertEquals(216, fitted.height)
        assertEquals(40 + (480 - 216) / 2, fitted.top)
    }

    @Test fun `the picture never leaves its box`() {
        val box = Rect(13, 7, 333, 211)
        for (w in 50..3000 step 173) for (h in 50..3000 step 191) {
            val r = ContentFit.inside(w, h, box)
            assertTrue("$w x $h -> $r", r.left >= box.left && r.top >= box.top && r.right <= box.right && r.bottom <= box.bottom)
            assertTrue(r.width > 0 && r.height > 0)
        }
    }

    @Test fun `the buffer is no bigger than what is shown and never scales up`() {
        assertEquals(216 to 480, ContentFit.buffer(1080, 2400, 600, 480))
        assertEquals(200 to 100, ContentFit.buffer(200, 100, 1920, 1080))
    }

    @Test fun `the buffer has even sides`() {
        for (w in 101..2500 step 97) {
            val (bw, bh) = ContentFit.buffer(w, 1777, 601, 479)
            assertTrue("$w -> $bw x $bh", bw % 2 == 0 && bh % 2 == 0 && bw > 0 && bh > 0)
        }
    }
}
