package dev.autobridge.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the page's bar shortens and comes back, in dp-sized steps at density 1. */
class AppBarStateTest {
    private fun state() = AppBarState(travel = 22, from = 40, top = 10)
    private fun AppBarState.drag(vararg ys: Int, range: Int = 2000) = ys.forEach { scrolled(it, range, gives = 20) }

    @Test fun shortensOncePastTheTopAndMovingDown() {
        val s = state()
        s.drag(10, 25, 38)
        assertFalse(s.collapsed)
        s.drag(60)
        assertTrue(s.collapsed)
    }

    @Test fun aSmallWobbleChangesNothing() {
        val s = state()
        s.drag(100)
        assertTrue(s.collapsed)
        s.drag(90, 100, 85, 100)
        assertTrue(s.collapsed)
    }

    @Test fun turningBackBringsItBack() {
        val s = state()
        s.drag(400, 390, 377)
        assertFalse(s.collapsed)
    }

    @Test fun reachingTheTopAlwaysBringsItBack() {
        val s = state()
        s.settle(20, collapsed = true)
        s.drag(9)
        assertFalse(s.collapsed)
    }

    @Test fun aPageThatBarelyScrollsKeepsItsBar() {
        val s = state()
        s.drag(30, 60, 79, range = 79)
        assertFalse(s.collapsed)
    }

    @Test fun aRestoredPositionIsNotAGesture() {
        val s = state()
        s.settle(900)
        assertFalse(s.collapsed)
        s.drag(905)
        assertFalse(s.collapsed)
    }

    @Test fun settingsColumnsStayInOrderAndNearlyLevel() {
        assertEquals(0, SettingsUi.columnBreak(emptyList()))
        assertEquals(0, SettingsUi.columnBreak(listOf(4)))
        assertEquals(1, SettingsUi.columnBreak(listOf(4, 4)))
        assertEquals(2, SettingsUi.columnBreak(listOf(4, 5, 4, 3, 1)))
        assertEquals(1, SettingsUi.columnBreak(listOf(9, 2, 2)))
    }
}
