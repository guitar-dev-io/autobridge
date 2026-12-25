package dev.autobridge.duoscreen.input

import android.content.ComponentName
import android.view.KeyEvent
import android.view.MotionEvent
import dev.autobridge.duoscreen.system.DuoScreenPrivilegedOps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DuoScreenRoutedOpsTest {
    private class Privileged(private val available: Boolean = true) : DuoScreenPrivilegedOps {
        val keys = ArrayList<Int>()
        override val isAvailable get() = available
        override fun launchOnDisplay(
            displayId: Int,
            packageName: String,
            component: ComponentName?,
            allowSecondInstance: Boolean,
        ) = true
        override fun hasTaskOnDisplay(displayId: Int): Boolean? = false
        override fun injectMotion(event: MotionEvent, displayId: Int) = true
        override fun injectKey(event: KeyEvent, displayId: Int): Boolean {
            keys += displayId
            return true
        }
    }

    private class Window(private val owned: Set<Int>, private val accepts: Boolean = true) : InAppPanes {
        val keys = ArrayList<Int>()
        override fun owns(displayId: Int) = displayId in owned
        override fun injectMotion(event: MotionEvent, displayId: Int) = accepts
        override fun injectKey(event: KeyEvent, displayId: Int): Boolean {
            keys += displayId
            return accepts
        }
    }

    private val event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)

    @Test
    fun anEventReachesExactlyOneSink() {
        val privileged = Privileged()
        val window = Window(owned = setOf(5))
        val ops = DuoScreenRoutedOps(privileged, window)
        ops.injectKey(event, 5)
        ops.injectKey(event, 6)
        assertEquals(listOf(5), window.keys)
        assertEquals(listOf(6), privileged.keys)
    }

    @Test
    fun aRefusalByTheOwnerIsNotRetriedOnTheOtherSink() {
        val privileged = Privileged()
        val ops = DuoScreenRoutedOps(privileged, Window(owned = setOf(5), accepts = false))
        assertFalse(ops.injectKey(event, 5))
        assertTrue(privileged.keys.isEmpty())
    }

    @Test
    fun anInAppPaneNeverReadsAsEmptyAndOthersAreAsked() {
        val ops = DuoScreenRoutedOps(Privileged(), Window(owned = setOf(5)))
        assertEquals(true, ops.hasTaskOnDisplay(5))
        assertEquals(false, ops.hasTaskOnDisplay(6))
    }

    @Test
    fun ownWindowsDoNotMakeThePrivilegedBackendLookReady() {
        assertFalse(DuoScreenRoutedOps(Privileged(available = false), Window(setOf(5))).isAvailable)
    }

    @Test
    fun nativeInputIsOffByDefaultAndGivesWayToAnExistingBackend() {
        fun status(enabled: Boolean, gate: Boolean = true, privileged: Boolean = false, own: Boolean = true) =
            NativeInputStatus.resolve(enabled, true, gate, privileged, own)
        assertEquals(NativeInputStatus.OFF, status(enabled = false))
        assertEquals(NativeInputStatus.BLOCKED_BY_SAFETY, status(enabled = true, gate = false))
        assertEquals(NativeInputStatus.EXISTING_BACKEND_IN_USE, status(enabled = true, privileged = true))
        assertEquals(NativeInputStatus.NO_OWN_PANE, status(enabled = true, own = false))
        assertEquals(NativeInputStatus.ACTIVE, status(enabled = true))
    }
}
