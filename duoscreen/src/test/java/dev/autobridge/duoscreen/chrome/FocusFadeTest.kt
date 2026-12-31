package dev.autobridge.duoscreen.chrome

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusFadeTest {
    private val fade = FocusFade(200)

    @Test fun theMarkMovesSmoothlyBothWays() {
        fade.moveTo(0, 0, animate = false)
        assertEquals(mapOf(0 to 1f), fade.levels(0))
        for ((from, to, start) in listOf(Triple(0, 1, 1_000L), Triple(1, 0, 2_000L))) {
            assertTrue(fade.moveTo(to, start))
            var last = 0f
            for (now in start..start + 200 step 16) {
                val levels = fade.levels(now)
                val level = levels[to] ?: 0f
                assertTrue("rises", level >= last)
                assertEquals("one full mark between them", 1f, level + (levels[from] ?: 0f), 0.001f)
                last = level
            }
            assertEquals(mapOf(to to 1f), fade.levels(start + 200))
            assertFalse(fade.running(start + 200))
        }
    }

    @Test fun turningBackHalfwayDoesNotJump() {
        fade.moveTo(0, 0, animate = false)
        fade.moveTo(1, 1_000)
        val before = fade.levels(1_050)
        fade.moveTo(0, 1_050)
        assertEquals(before, fade.levels(1_050))
        assertEquals(mapOf(0 to 1f), fade.levels(1_250))
    }

    @Test fun theSamePaneAgainStartsNothing() {
        fade.moveTo(1, 0)
        assertFalse(fade.moveTo(1, 500))
        assertFalse(fade.running(500))
    }

    @Test fun withAnimationsOffItIsThereAtOnce() {
        fade.moveTo(0, 0, animate = false)
        fade.moveTo(1, 10, animate = false)
        assertEquals(mapOf(1 to 1f), fade.levels(10))
    }
}
