package dev.autobridge.duoscreen.source

import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.view.Surface
import dev.autobridge.duoscreen.layout.DuoScreenLayout.Rect
import dev.autobridge.duoscreen.render.DuoScreenCompositor

/**
 * Something a pane can show besides an app: a picture AutoBridge itself produces. It needs no
 * display of its own and so none of the privileges an app pane does.
 *
 * A source is stored for a pane where a package name would be, under an [id] no package can have
 * (it holds a colon), so saved layouts, presets and swapping need to know nothing about it.
 */
interface DuoPaneSource {
    val id: String

    /** Its name in the app pickers and on the Arrange card. */
    fun label(): String
    fun icon(): Drawable?

    /** Starts it in a pane; null when it cannot be shown there. */
    fun open(host: DuoPaneHost): Session?

    /** One pane showing the source. Called on the main thread. */
    interface Session {
        /** The pane's shape settled at [rect]. */
        fun resize(rect: Rect)

        /** The car took the screen away, or gave it back: nothing should be drawn in between. */
        fun setVisible(visible: Boolean)

        /** A tap at [x],[y] of the pane, in pixels from its corner. */
        fun tap(x: Int, y: Int)

        /** A drag over the pane, in pixels; positive [dy] moves on to what is further down. */
        fun scroll(dx: Int, dy: Int) {}

        /** Paints over the pane, in the session's coordinates; [rect] is where the pane is now. */
        fun drawOver(canvas: Canvas, rect: Rect) {}
        fun close()
    }
}

/** What the session gives a source to work with. */
interface DuoPaneHost {
    val compositor: DuoScreenCompositor
    val paneId: Int

    /** Where the pane's picture is drawn. */
    val surface: Surface
    val rect: Rect

    /** The head unit's own density. */
    val dpi: Int

    /** Asks for [DuoPaneSource.Session.drawOver] again. */
    fun redraw()

    /** A short word to the driver. */
    fun message(text: String)
}

/** The sources there are. :duoscreen cannot see the app's, so the app hands them over. */
object DuoPaneSources {
    private const val PREFIX = "autobridge:"

    @Volatile var available: () -> List<DuoPaneSource> = { emptyList() }

    /** Whether a stored pane is a source rather than an app, even one switched off since. */
    fun isSource(id: String?): Boolean = id != null && id.startsWith(PREFIX)

    fun find(id: String?): DuoPaneSource? = if (isSource(id)) available().firstOrNull { it.id == id } else null

    fun idOf(name: String): String = PREFIX + name
}
