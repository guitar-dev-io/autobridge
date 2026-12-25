package dev.autobridge

import dev.autobridge.core.model.Insets
import dev.autobridge.core.model.RotationMode
import dev.autobridge.input.DisplayProfile
import dev.autobridge.input.DisplayTransform
import dev.autobridge.input.LiveDrag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveDragTest {
    private val sent = mutableListOf<LiveDrag.Segment>()
    private val drag = LiveDrag { sent += it }

    private fun move(dx: Float, dy: Float) = drag.moveBy(dx, dy, WIDTH, HEIGHT)

    @Test fun fingerGoesDownOnceAndStaysDown() {
        repeat(3) {
            move(0f, -50f)
            drag.onSegmentDone(true)
        }
        assertEquals(listOf(true, false, false), sent.map { it.first })
        assertTrue(sent.none { it.last })
        assertFalse(drag.isIdle)
    }

    @Test fun everySegmentStartsWhereTheLastOneEnded() {
        listOf(13.4f, -7.7f, 80.2f, 0.4f, 0.4f, 0.4f).forEach {
            move(it, -it)
            drag.onSegmentDone(true)
        }
        sent.zipWithNext { a, b ->
            assertEquals(a.toX, b.fromX)
            assertEquals(a.toY, b.fromY)
        }
        // Fractions are carried over, not lost.
        assertEquals(WIDTH / 2 + 87, sent.last().toX)
    }

    @Test fun distancesDuringASegmentGoOutTogether() {
        repeat(5) { move(0f, -20f) }
        assertEquals(1, sent.size)
        drag.onSegmentDone(true)
        assertEquals(2, sent.size)
        assertEquals(-80, sent[1].toY - sent[1].fromY)
    }

    @Test fun finishLiftsWithoutMoving() {
        move(0f, -50f)
        drag.onSegmentDone(true)
        drag.finish()
        val lift = sent.last()
        assertTrue(lift.last)
        assertEquals(lift.fromY, lift.toY)
        drag.onSegmentDone(true)
        assertTrue(drag.isIdle)
        assertEquals(2, sent.size)
    }

    @Test fun flingLiftsWhileMovingInTheDirectionOfTheDrag() {
        listOf(-2000f, 2000f).forEach { velocity ->
            sent.clear()
            val drag = LiveDrag { sent += it }
            drag.moveBy(0f, -50f, WIDTH, HEIGHT)
            drag.onSegmentDone(true)
            assertTrue(drag.fling(0f, velocity))
            assertTrue(sent.last().last)
            assertEquals(-64, sent.last().toY - sent.last().fromY)
        }
    }

    @Test fun flingWithoutADragIsLeftToTheCaller() {
        assertFalse(drag.fling(0f, 1000f))
        assertTrue(sent.isEmpty())
    }

    @Test fun longDragTakesHoldAgainInTheMiddleAndCoversTheWholeDistance() {
        move(0f, -2500f)
        while (sent.isNotEmpty() && !drag.isIdle && sent.size < 20) {
            val before = sent.size
            drag.onSegmentDone(true)
            if (sent.size == before) break
        }
        assertEquals(-2500, sent.sumOf { it.toY - it.fromY })
        val lifts = sent.filter { it.last }
        assertEquals(2, lifts.size)
        // Held still first, so the app does not throw the content on.
        assertTrue(lifts.all { it.fromY == it.toY && it.durationMs > 40 })
        assertTrue(sent.filter { it.first }.all { it.fromY == HEIGHT / 2 })
        assertTrue(sent.all { it.toY in HEIGHT / 20 until HEIGHT - HEIGHT / 20 })
    }

    @Test fun failedSegmentStartsAFreshDrag() {
        move(0f, -50f)
        drag.onSegmentDone(false)
        assertTrue(drag.isIdle)
        move(0f, -10f)
        assertTrue(sent.last().first)
        assertEquals(-10, sent.last().toY - sent.last().fromY)
    }

    @Test fun rotatingThePhoneLiftsTheFinger() {
        move(0f, -50f)
        drag.onSegmentDone(true)
        drag.moveBy(0f, -50f, HEIGHT, WIDTH)
        assertTrue(sent.last().last)
        drag.onSegmentDone(true)
        drag.moveBy(0f, -50f, HEIGHT, WIDTH)
        assertEquals(HEIGHT / 2, sent.last().fromX)
    }

    @Test fun invalidDistancesAreIgnored() {
        move(Float.NaN, 1f)
        drag.moveBy(5f, 5f, 0, HEIGHT)
        assertTrue(sent.isEmpty())
    }

    @Test fun carDistanceMatchesTwoMappedPointsInEveryRotation() {
        for (mode in RotationMode.entries) for ((w, h) in listOf(WIDTH to HEIGHT, HEIGHT to WIDTH)) {
            val info = DisplayTransform.resolve(
                1280, 720, w, h, DisplayProfile.FIT, mode, Insets.ZERO, Insets.ZERO, null, 0f, 0f
            )!!
            val from = info.mapPoint(640f, 360f)!!
            val to = info.mapPoint(660f, 330f)!!
            val delta = info.mapDelta(20f, -30f)!!
            assertEquals("$mode x", to.x - from.x, delta.x, 0.01f)
            assertEquals("$mode y", to.y - from.y, delta.y, 0.01f)
        }
    }

    private companion object {
        const val WIDTH = 1080
        const val HEIGHT = 2400
    }
}
