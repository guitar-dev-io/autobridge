package dev.autobridge.livemap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveMapStatusTest {
    private val live = LiveMapStatus().requested().resized(1080, 2400).visibility(true)

    @Test fun `a consent leads through connecting to a live picture`() {
        assertEquals(LiveMapState.CONNECTING, LiveMapStatus().requested().state)
        assertEquals(LiveMapState.CAPTURING, live.state)
        assertEquals(1080 to 2400, live.contentWidth to live.contentHeight)
    }

    @Test fun `a hidden map is paused, not live, and comes back by itself`() {
        val hidden = live.visibility(false)
        assertEquals(LiveMapState.PAUSED, hidden.state)
        assertTrue(hidden.isLive)
        assertEquals(live, hidden.visibility(true))
    }

    @Test fun `a turned phone changes the shape and nothing else`() {
        val turned = live.resized(2400, 1080)
        assertEquals(LiveMapState.CAPTURING, turned.state)
        assertEquals(2400 to 1080, turned.contentWidth to turned.contentHeight)
        assertEquals(live, live.resized(0, 1080))
    }

    @Test fun `stopping clears everything but an error stays to be read`() {
        assertEquals(LiveMapStatus(), live.stopped())
        val failed = live.failed(LiveMapError.WRONG_CONTENT)
        assertSame(failed, failed.stopped())
        assertEquals(LiveMapState.CONNECTING, failed.requested().state)
        assertNull(failed.requested().error)
    }

    @Test fun `a map without new pictures says so until one comes`() {
        assertFalse(live.quietFor(LiveMapStatus.STILL_AFTER_MS - 1).still)
        val still = live.quietFor(LiveMapStatus.STILL_AFTER_MS)
        assertTrue(still.still)
        assertEquals(LiveMapState.CAPTURING, still.state)
        assertEquals(live, still.quietFor(0))
        assertFalse(still.visibility(false).still)
        assertFalse(live.visibility(false).quietFor(LiveMapStatus.STILL_AFTER_MS).still)
    }

    @Test fun `callbacks that arrive after the end change nothing`() {
        val ended = live.stopped()
        assertEquals(ended, ended.visibility(true))
        assertEquals(ended, ended.resized(10, 10))
        val unsupported = LiveMapStatus(LiveMapState.UNSUPPORTED)
        assertEquals(unsupported, unsupported.visibility(true))
    }
}

class LiveMapLoopGuardTest {
    private fun films(front: Boolean = true, visible: Boolean = true, arriving: Boolean = true, w: Int = 1080, h: Int = 2400) =
        LiveMapLoopGuard.filmsItself(front, visible, arriving, w, h, 1080, 2400)

    @Test fun `the entire screen or AutoBridge itself is caught`() = assertTrue(films())

    @Test fun `a map hidden behind AutoBridge is not`() = assertFalse(films(visible = false))

    // Seen on Android 15: the size stays the full screen's, "visible" stays true, the pictures stop.
    @Test fun `a map in picture in picture is not`() = assertFalse(films(arriving = false))

    @Test fun `a map beside AutoBridge is not`() {
        assertFalse(films(h = 1180))
        assertFalse(films(w = 480, h = 270))
        assertFalse(films(front = false))
    }

    @Test fun `an unknown size is not judged`() = assertFalse(films(w = 0, h = 0))
}

class LiveMapOutputsTest {
    private data class Out(val name: String, val priority: Int)

    private val outputs = LiveMapOutputs<Out> { it.priority }
    private val phone = Out("phone", 0)
    private val home = Out("home", 1)
    private val duo = Out("duo", 1)

    @Test fun `the car wins over the phone whatever the order`() {
        outputs.add(home)
        outputs.add(phone)
        assertEquals(home, outputs.current)
    }

    @Test fun `the last car screen to ask has it and gives it back`() {
        outputs.add(phone)
        outputs.add(home)
        outputs.add(duo)
        assertEquals(duo, outputs.current)
        outputs.remove(duo)
        assertEquals(home, outputs.current)
        outputs.remove(home)
        assertEquals(phone, outputs.current)
        outputs.remove(phone)
        assertNull(outputs.current)
    }

    @Test fun `asking twice does not leave one behind`() {
        outputs.add(home)
        outputs.add(home)
        outputs.remove(home)
        assertNull(outputs.current)
    }
}

class LiveMapPacingTest {
    @Test fun `the tightest limit wins`() {
        assertEquals(30, LiveMapPacing.fps(null, false))
        assertEquals(20, LiveMapPacing.fps(20, false))
        assertEquals(15, LiveMapPacing.fps(20, true))
        assertEquals(29L, LiveMapPacing.intervalMs(null, false))
        assertTrue(LiveMapPacing.intervalMs(null, true) > LiveMapPacing.intervalMs(20, false))
    }
}
