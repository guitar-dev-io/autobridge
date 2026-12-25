package dev.autobridge.duoscreen.input

import android.app.Presentation
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import dev.autobridge.logging.StructuredLog
import java.util.concurrent.ConcurrentHashMap

/** AutoBridge's own content for a pane, built by :app (this module cannot see its browser). */
interface NativePaneContent {
    val view: View
    fun reload()
    fun destroy()
}

/** Pane displays whose content lives in this process, so input needs no privilege to reach it. */
interface InAppPanes {
    fun owns(displayId: Int): Boolean
    fun injectMotion(event: MotionEvent, displayId: Int): Boolean
    fun injectKey(event: KeyEvent, displayId: Int): Boolean
}

/**
 * Experimental Android Auto native input (off by default, see
 * [dev.autobridge.duoscreen.layout.DuoScreenStore.experimentalNativeInput]).
 *
 * The gestures the car host reports through `SurfaceCallback` are handed straight to a
 * [Presentation] this app shows on a pane display it created itself. Everything here is ordinary
 * public API on our own window: no Developer options, ADB, Shizuku or root.
 *
 * It reaches **only** these windows. Another app on a pane can be neither launched nor touched this
 * way; that stays with [dev.autobridge.duoscreen.system.DuoScreenOps].
 *
 * Views are only touched on the main thread. Events arriving from the controller's input thread are
 * copied and posted, which keeps their order.
 */
object AndroidAutoInputBackend : InAppPanes {
    private const val TAG = "AutoBridgeDuoNative"

    @Volatile
    var contentProvider: ((Context) -> NativePaneContent)? = null

    /** The app's parked/feature policy. Closed until :app installs it. */
    @Volatile
    var gate: () -> Boolean = { false }

    private class Pane(val presentation: Presentation, val content: NativePaneContent)

    private val panes = ConcurrentHashMap<Int, Pane>()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    override fun owns(displayId: Int): Boolean = panes.containsKey(displayId)

    /** Puts our content on [displayId], which this app must have created. Main thread only. */
    fun show(context: Context, displayId: Int): Boolean {
        val provider = contentProvider ?: return false
        if (!gate()) return false
        dismiss(displayId)
        return attach(context.applicationContext, displayId, provider, existing = null)
    }

    /**
     * Opens the window for [displayId] around [existing] content, or content built in it. Android
     * dismisses a Presentation by itself when its display changes size (a seam drag, a preset),
     * so a dismissal we did not ask for opens a new window around the same content, page and all.
     */
    private fun attach(
        context: Context,
        displayId: Int,
        provider: (Context) -> NativePaneContent,
        existing: NativePaneContent?,
    ): Boolean {
        val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(displayId)
            ?: return false
        var content = existing
        return runCatching {
            val presentation = object : Presentation(context, display, android.R.style.Theme_Black_NoTitleBar_Fullscreen) {
                override fun onCreate(savedInstanceState: Bundle?) {
                    super.onCreate(savedInstanceState)
                    val built = content ?: provider(this.context).also { content = it }
                    (built.view.parent as? ViewGroup)?.removeView(built.view)
                    setContentView(built.view, ViewGroup.LayoutParams(-1, -1))
                    window?.setLayout(-1, -1)
                    // No input method for this window: the car keyboard commits text itself, and a
                    // tapped field must not open the phone's.
                    window?.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
                }
            }
            presentation.show()
            val pane = Pane(presentation, content ?: error("content was not built"))
            panes[displayId] = pane
            presentation.setOnDismissListener {
                // Still registered, so this was the system's doing and not dismiss().
                if (panes[displayId] === pane && !attach(context, displayId, provider, pane.content)) {
                    StructuredLog.w(TAG, "Display $displayId lost its in-app content")
                    dismiss(displayId)
                }
            }
        }.onFailure {
            StructuredLog.w(TAG, "No in-app content on display $displayId: ${it.message}")
            if (existing == null) content?.destroy()
        }.isSuccess
    }

    fun dismiss(displayId: Int) {
        val pane = panes.remove(displayId) ?: return
        runCatching { pane.presentation.dismiss() }
        runCatching { pane.content.destroy() }
    }

    fun reload(displayId: Int): Boolean {
        val pane = panes[displayId] ?: return false
        onMain { pane.content.reload() }
        return true
    }

    override fun injectMotion(event: MotionEvent, displayId: Int): Boolean {
        // A release always goes through, so a gate closing mid-gesture leaves no finger down.
        val release = event.actionMasked == MotionEvent.ACTION_UP ||
            event.actionMasked == MotionEvent.ACTION_CANCEL
        if (!owns(displayId) || !(release || gate())) return false
        // The caller recycles its event as soon as this returns.
        val copy = MotionEvent.obtain(event)
        onMain {
            panes[displayId]?.presentation?.window?.decorView?.dispatchTouchEvent(copy)
            copy.recycle()
        }
        return true
    }

    override fun injectKey(event: KeyEvent, displayId: Int): Boolean {
        if (!owns(displayId) || !gate()) return false
        onMain { panes[displayId]?.presentation?.window?.decorView?.dispatchKeyEvent(event) }
        return true
    }

    /**
     * Commits [text] to the focused field through its own InputConnection, so Thai goes in without
     * a clipboard paste. Returns whether it was queued; a pane with no focused field drops it.
     */
    fun typeText(displayId: Int, text: String, submit: Boolean): Boolean {
        if (!owns(displayId) || !gate()) return false
        onMain {
            val focused = panes[displayId]?.presentation?.window?.decorView?.findFocus()
            val connection = focused?.onCreateInputConnection(EditorInfo())
            if (focused == null || connection == null) {
                StructuredLog.w(TAG, "No focused text field on display $displayId")
                return@onMain
            }
            // A WebView's connection lives on its own thread.
            (connection.handler ?: mainHandler).post {
                if (text.isNotEmpty()) connection.commitText(text, 1)
                if (submit) {
                    listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).forEach { action ->
                        connection.sendKeyEvent(
                            KeyEvent(0L, 0L, action, KeyEvent.KEYCODE_ENTER, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0)
                        )
                    }
                }
            }
        }
        return true
    }

    private fun onMain(work: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) work() else mainHandler.post(work)
    }
}
