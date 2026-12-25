package dev.autobridge.input

import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import dev.autobridge.core.model.Feature
import dev.autobridge.core.policy.FeaturePolicy
import dev.autobridge.settings.MirrorSettings

/**
 * Runs [LiveDrag] on its own thread and hands its segments to the privileged pointer (when the
 * user turned real touch on) or to the Accessibility service. The car callbacks only post here,
 * so a slow phone never holds up the car screen.
 */
object LiveDragController {
    private const val TAG = "AutoBridgeLiveDrag"
    /** No distance for this long means the finger stopped or lifted. */
    private const val IDLE_MS = 180L
    /** An injector that never answers must not block every later drag. */
    private const val STUCK_MS = 1_000L

    private enum class Sink { REAL_TOUCH, ACCESSIBILITY }

    private val handler by lazy {
        Handler(HandlerThread("AutoBridgeLiveDrag").apply { start() }.looper)
    }
    private val drag = LiveDrag(::send)
    private var sink: Sink? = null
    private var sequence = 0
    private val afterDrag = ArrayDeque<() -> Unit>()

    /** True from the first distance until the finger is up; read from the car callbacks. */
    @Volatile
    private var busy = false

    private val idle = Runnable {
        drag.finish()
        update()
    }

    /** Returns false when nothing here can hold a finger down, so the caller can fall back. */
    fun moveBy(dx: Float, dy: Float, phoneWidth: Int, phoneHeight: Int): Boolean {
        if (!busy && availableSink() == null) return false
        busy = true
        handler.post {
            drag.moveBy(dx, dy, phoneWidth, phoneHeight)
            handler.removeCallbacks(idle)
            handler.postDelayed(idle, IDLE_MS)
            update()
        }
        return true
    }

    /** Returns false when no drag is running. */
    fun fling(velocityX: Float, velocityY: Float): Boolean {
        if (!busy) return false
        handler.post {
            drag.fling(velocityX, velocityY)
            update()
        }
        return true
    }

    /**
     * Lifts the finger and then runs [gesture]: Android cancels one gesture when the next starts.
     * Returns false, without running it, when no drag is running. Never waits, because the
     * Accessibility service reports back through the main thread the car callbacks run on.
     */
    fun runAfterDrag(gesture: () -> Unit): Boolean {
        if (!busy) return false
        handler.post {
            afterDrag += gesture
            drag.finish()
            update()
        }
        return true
    }

    private fun update() {
        if (!drag.isIdle) return
        while (true) (afterDrag.removeFirstOrNull() ?: break)()
        // A distance posted meanwhile sets this again when it runs.
        busy = false
    }

    private fun availableSink(): Sink? = when {
        // Without the Accessibility service this is the only way to hold a finger down.
        (MirrorSettings.realTouchEnabled || !AccessibilityInputBackend.isAvailable) &&
            ShizukuInputBackend.isAvailable &&
            ShizukuInputBackend.isRealTouchAvailable -> Sink.REAL_TOUCH
        AccessibilityInputBackend.isAvailable -> Sink.ACCESSIBILITY
        else -> null
    }

    private fun send(segment: LiveDrag.Segment) {
        busy = true
        val id = ++sequence
        val answer = { success: Boolean ->
            handler.post { onAnswer(id, success) }
            Unit
        }
        if (segment.first) sink = availableSink()
        // Policy can close mid-drag (the car started moving). The finger is then lifted where it
        // is; it must never be left down on the phone.
        val allowed = FeaturePolicy.app.isAvailable(Feature.TOUCH)
        if (!allowed && segment.first) {
            answer(false)
            return
        }
        val safe = if (allowed) segment else segment.copy(
            toX = segment.fromX, toY = segment.fromY, durationMs = LiveDrag.LIFT_MS, last = true
        )
        val done = if (allowed) answer else { _: Boolean -> answer(false) }
        handler.postDelayed({ onAnswer(id, false) }, STUCK_MS)
        when (sink) {
            Sink.REAL_TOUCH -> done(sendRealTouch(safe))
            Sink.ACCESSIBILITY -> {
                val service = AutoBridgeAccessibilityService.instance
                if (service == null || !service.dragSegment(safe, handler, done)) done(false)
            }
            null -> done(false)
        }
    }

    private fun onAnswer(id: Int, success: Boolean) {
        if (id != sequence) return
        // One answer per segment: the timeout above still fires after a normal one.
        sequence++
        if (!success) Log.d(TAG, "Drag segment not delivered")
        drag.onSegmentDone(success)
        update()
    }

    private fun sendRealTouch(segment: LiveDrag.Segment): Boolean {
        val started = SystemClock.uptimeMillis()
        val moved = segment.toX != segment.fromX || segment.toY != segment.fromY
        val sent = (!segment.first || ShizukuInputBackend.dragDown(segment.fromX, segment.fromY)) && run {
            val rest = segment.durationMs - (SystemClock.uptimeMillis() - started)
            if (rest > 0) SystemClock.sleep(rest)
            (!moved || ShizukuInputBackend.dragMove(segment.toX, segment.toY)) &&
                (!segment.last || ShizukuInputBackend.dragUp(segment.toX, segment.toY))
        }
        if (!sent) ShizukuInputBackend.cancelRealTouch()
        return sent
    }
}
