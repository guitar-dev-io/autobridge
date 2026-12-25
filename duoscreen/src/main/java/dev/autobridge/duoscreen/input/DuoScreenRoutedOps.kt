package dev.autobridge.duoscreen.input

import android.view.KeyEvent
import android.view.MotionEvent
import dev.autobridge.duoscreen.system.DuoScreenPrivilegedOps

/**
 * Sends each input event to exactly one sink: the in-app window when it owns the display,
 * otherwise the privileged backend. A refusal by the owner is final, never retried on the other,
 * so no event can arrive twice. With the experimental input off nothing is owned and every call
 * passes through to [privileged] unchanged.
 */
class DuoScreenRoutedOps(
    private val privileged: DuoScreenPrivilegedOps,
    private val inApp: InAppPanes,
) : DuoScreenPrivilegedOps by privileged {
    override val isAvailable: Boolean get() = privileged.isAvailable

    override fun injectMotion(event: MotionEvent, displayId: Int): Boolean =
        if (inApp.owns(displayId)) inApp.injectMotion(event, displayId)
        else privileged.injectMotion(event, displayId)

    override fun injectKey(event: KeyEvent, displayId: Int): Boolean =
        if (inApp.owns(displayId)) inApp.injectKey(event, displayId)
        else privileged.injectKey(event, displayId)

    /** Our window is there for as long as the display is; there is no task to lose. */
    override fun hasTaskOnDisplay(displayId: Int): Boolean? =
        if (inApp.owns(displayId)) true else privileged.hasTaskOnDisplay(displayId)
}
