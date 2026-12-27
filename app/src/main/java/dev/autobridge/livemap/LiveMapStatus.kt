package dev.autobridge.livemap

/** What the live map can say about itself; every surface showing it draws one of these. */
enum class LiveMapState { UNSUPPORTED, DISCONNECTED, CONNECTING, CAPTURING, PAUSED, ERROR }

enum class LiveMapError {
    /** The capture could not start (service refused, consent already spent). */
    START_FAILED,

    /** The capture started but Android gave no display to draw it into. */
    DISPLAY_FAILED,

    /** "Entire screen" was picked, or AutoBridge itself: it would film its own picture of itself. */
    WRONG_CONTENT,

    /** Android stopped serving a capture it still calls running; only a new consent helps. */
    CAPTURE_LOST
}

/**
 * The live map's state and how each event moves it. Pure, so the lifecycle is a JVM test; the
 * Android side ([LiveMapSession]) only feeds it.
 */
data class LiveMapStatus(
    val state: LiveMapState = LiveMapState.DISCONNECTED,
    val contentWidth: Int = 0,
    val contentHeight: Int = 0,
    val error: LiveMapError? = null,
    /** Android says the map is visible, but no new picture has come for a while. */
    val still: Boolean = false
) {
    /** A capture is running, whether or not it has a picture right now. */
    val isLive: Boolean
        get() = state == LiveMapState.CONNECTING || state == LiveMapState.CAPTURING || state == LiveMapState.PAUSED

    fun requested() = LiveMapStatus(LiveMapState.CONNECTING)

    /**
     * Android's word on whether the shared window is on screen. A hidden window stops drawing, so
     * this is a pause and is shown as one: the last picture must never pass for a live map.
     */
    fun visibility(visible: Boolean): LiveMapStatus =
        if (!isLive) this
        else copy(state = if (visible) LiveMapState.CAPTURING else LiveMapState.PAUSED, still = still && visible)

    /**
     * A map that is not moving sends no pictures, and neither does one in picture in picture:
     * Android stops the capture there without a word and still calls it visible. The two cannot be
     * told apart, so the screen says the picture is not updating rather than let it pass for live.
     */
    fun quietFor(ms: Long): LiveMapStatus = copy(still = state == LiveMapState.CAPTURING && ms >= STILL_AFTER_MS)

    fun resized(width: Int, height: Int): LiveMapStatus =
        if (!isLive || width <= 0 || height <= 0) this else copy(contentWidth = width, contentHeight = height)

    fun failed(error: LiveMapError) = LiveMapStatus(LiveMapState.ERROR, error = error)

    /** An error stays to be read; the capture ending because of it must not wipe it. */
    fun stopped(): LiveMapStatus = if (state == LiveMapState.ERROR) this else LiveMapStatus()

    companion object {
        const val STILL_AFTER_MS = 8_000L
    }
}

/**
 * Spots a capture that is filming AutoBridge. Android does not tell an app what was picked in the
 * system dialog, but it does say whether the picked content is visible: while AutoBridge fills the
 * phone's screen, a single other app is hidden behind it. Content that still reads as visible *and*
 * is as big as the screen is therefore the entire screen, or AutoBridge itself.
 *
 * A split-screen map is visible beside AutoBridge too, but smaller than the screen, so it passes. A
 * map in picture in picture keeps its old full size and "visible", yet sends no pictures, so only a
 * capture that is still sending them is judged.
 */
object LiveMapLoopGuard {
    fun filmsItself(
        ownFullscreenInFront: Boolean,
        contentVisible: Boolean,
        picturesArriving: Boolean,
        contentWidth: Int,
        contentHeight: Int,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        if (!ownFullscreenInFront || !contentVisible || !picturesArriving) return false
        if (contentWidth <= 0 || contentHeight <= 0) return false
        return contentWidth >= screenWidth && contentHeight >= screenHeight
    }
}

/**
 * Notices a capture Android no longer serves. Another capture of the phone's screen starting while
 * the map is hidden breaks ours for good: the picture freezes or turns white, and the map still
 * counts as visible. Two things give it away:
 * - a working capture reports its content's size within moments of every change to its display,
 *   hidden or not, and a broken one does not;
 * - the other capture makes Android repeat the same size to us when nothing of ours changed. That
 *   alone may be harmless, so it is only a reason to make a change and see whether it is answered.
 *
 * A missing answer is asked for once more, since giving up costs the user a new consent.
 */
class LiveMapWatchdog {
    enum class Verdict { WAIT, FINE, ASK_AGAIN, LOST }

    /** The change still without an answer. */
    private var openMs: Long? = null
    private var lastChangeMs: Long? = null
    private var lastReportMs: Long? = null
    private var asked = false

    /** The change was made only to see it answered. */
    private var testing = false

    /** A late report ended a test and another was asked for. */
    private var retested = false

    /** The display was resized or pointed at another Surface. */
    fun changed(nowMs: Long) {
        openMs = nowMs
        lastChangeMs = nowMs
    }

    /** As [changed], for a change with no other purpose. */
    fun test(nowMs: Long) {
        testing = true
        changed(nowMs)
    }

    /** Android reported the content's size. True when that is suspect and calls for a [test]. */
    fun reported(nowMs: Long, sameSize: Boolean): Boolean {
        // Android sends two or three at once; the first of them is judged for all.
        val repeated = openMs == null && (lastReportMs?.let { nowMs - it <= PROMPT_MS } ?: false)
        lastReportMs = nowMs
        if (repeated) return false
        val prompt = lastChangeMs?.let { nowMs - it <= PROMPT_MS } ?: false
        // A late one during a test may be the other capture again, or a slow phone: test once more.
        val lateAnswer = testing && openMs != null
        val suspect = sameSize && !prompt && !(lateAnswer && retested)
        retested = suspect && lateAnswer
        openMs = null
        asked = false
        testing = false
        return suspect
    }

    fun reset() {
        openMs = null
        lastChangeMs = null
        lastReportMs = null
        asked = false
        testing = false
        retested = false
    }

    fun check(nowMs: Long): Verdict {
        val since = openMs ?: return Verdict.FINE
        if (nowMs - since < ANSWER_MS) return Verdict.WAIT
        if (asked) return Verdict.LOST
        asked = true
        return Verdict.ASK_AGAIN
    }

    companion object {
        const val ANSWER_MS = 2_500L

        /** Answers take 0.1 to 0.35 s; a later report probably has another cause. */
        const val PROMPT_MS = 600L

        /** From a suspect report to the test. Another capture ending brings a second one. */
        const val TEST_AFTER_MS = 4_000L
    }
}

/**
 * Who gets the picture. Android allows one display per capture, so one screen shows it at a time:
 * the highest [priority], and among equals the last to ask. When that one leaves, the next gets it
 * back.
 */
class LiveMapOutputs<T : Any>(private val priority: (T) -> Int) {
    private val waiting = ArrayList<T>()

    val current: T? get() = waiting.maxByOrNull { priority(it) * STEP + waiting.indexOf(it) }

    fun add(output: T) {
        waiting.remove(output)
        waiting.add(output)
    }

    fun remove(output: T) = waiting.remove(output)

    operator fun contains(output: T) = output in waiting

    private companion object {
        const val STEP = 1_000
    }
}
