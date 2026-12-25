package dev.autobridge.duoscreen.source

import android.graphics.drawable.Drawable
import android.view.Surface
import java.util.concurrent.ConcurrentHashMap

/**
 * Something other than a phone app that fills a pane: it draws straight onto the pane's surface, so
 * the pane has no VirtualDisplay and needs neither Shizuku nor root. A decoded video stream is the
 * reason this exists; the pane layout, the seam, the presets and the compositor are the ones app
 * panes use.
 *
 * A pane holds a source by its [DuoPaneSources] id, in the place a package name otherwise goes.
 * Every call here arrives on the controller's thread (main).
 */
interface DuoPaneSource {
    /** What the pane is called on its Arrange card. */
    val label: String
    val icon: Drawable? get() = null

    /** What the controller does for a source: both calls may come from any thread. */
    interface Host {
        /** The picture's own size. From then on it is shown whole, never stretched or cropped. */
        fun onContentSize(width: Int, height: Int)

        /** Covers the pane with a note while there is no live picture; null takes it down. */
        fun onNotice(notice: Notice?)
    }

    data class Notice(val title: String, val body: String)

    /** [surface] is drawable from here until [detach] returns, and belongs to the pane. */
    fun attach(surface: Surface, width: Int, height: Int, dpi: Int, host: Host)

    /** The pane settled on a new size; its surface's default buffer size already follows. */
    fun resized(width: Int, height: Int, dpi: Int) {}

    /** False while the session has nothing to draw on, so nobody would take the frames. */
    fun shown(shown: Boolean) {}

    /** Must have stopped drawing when it returns: the surface is destroyed next. */
    fun detach()

    /** Touches in the picture's own pixels, 0 until [width] x [height] of the last content size. */
    fun tap(x: Int, y: Int) {}
    fun scroll(dx: Int, dy: Int) {}
    fun fling(velocityX: Int, velocityY: Int) {}
}

/** The sources panes can name. Ids carry a colon, which no package name can. */
object DuoPaneSources {
    const val PREFIX = "autobridge.source:"

    private val factories = ConcurrentHashMap<String, () -> DuoPaneSource>()

    fun register(id: String, create: () -> DuoPaneSource) {
        require(isSource(id)) { "Not a source id: $id" }
        factories[id] = create
    }

    fun unregister(id: String) { factories.remove(id) }

    fun isSource(packageName: String?): Boolean = packageName?.startsWith(PREFIX) == true

    fun create(id: String): DuoPaneSource? = factories[id]?.invoke()
}
