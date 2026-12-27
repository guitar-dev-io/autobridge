package dev.autobridge.livemap

/** What the live map can say about itself; every surface showing it draws one of these. */
enum class LiveMapState { UNSUPPORTED, DISCONNECTED, CONNECTING, CAPTURING, PAUSED, ERROR }

enum class LiveMapError {
    /** The capture could not start (service refused, consent already spent). */
    START_FAILED,

    /** The capture started but Android gave no display to draw it into. */
    DISPLAY_FAILED,

    /** "Entire screen" was picked, or AutoBridge itself: it would film its own picture of itself. */
    WRONG_CONTENT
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
