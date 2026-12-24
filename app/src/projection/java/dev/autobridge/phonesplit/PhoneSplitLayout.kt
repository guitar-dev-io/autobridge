package dev.autobridge.phonesplit

import androidx.annotation.StringRes
import dev.autobridge.R
import dev.autobridge.duoscreen.layout.DuoScreenLayout.Bounds
import dev.autobridge.duoscreen.layout.DuoScreenLayout.Rect
import dev.autobridge.duoscreen.layout.DuoScreenPreset
import dev.autobridge.duoscreen.layout.DuoScreenPresetGeometry

/** What a pane shows. The ordinal is the pane id in the compositor. */
enum class PhoneSplitPane {
    /** The phone's screen, with the app the driver picked in front. */
    PHONE_APP,

    /** AutoBridge's own car browser. */
    WEB
}

/** The arrangements the layout button steps through. Ratios are first pane : second pane. */
enum class PhoneSplitLayout(@param:StringRes val label: Int, val firstShare: Float?) {
    HALF(R.string.phone_split_layout_half, 0.5f),
    WIDE_FIRST(R.string.phone_split_layout_wide_first, 0.7f),
    WIDE_SECOND(R.string.phone_split_layout_wide_second, 0.3f),
    APP_ONLY(R.string.phone_split_layout_app_only, null),
    WEB_ONLY(R.string.phone_split_layout_web_only, null);

    fun next(): PhoneSplitLayout = entries[(ordinal + 1) % entries.size]
}

/** Where each pane sits, and which one a touch belongs to. Pure, so it is a JVM test. */
object PhoneSplitGeometry {
    /** The gap between the panes, in pixels. */
    const val SEAM_PX = 8

    /** The panes [layout] shows, with their rects; a pane that is not in the map is hidden. */
    fun rects(layout: PhoneSplitLayout, swapped: Boolean, width: Int, height: Int): Map<PhoneSplitPane, Rect> {
        if (width <= 0 || height <= 0) return emptyMap()
        val whole = Rect(0, 0, width, height)
        val share = layout.firstShare ?: return mapOf(
            (if (layout == PhoneSplitLayout.APP_ONLY) PhoneSplitPane.PHONE_APP else PhoneSplitPane.WEB) to whole
        )
        val bounds = Bounds(width, height, barPx = SEAM_PX)
        // The same rule Duo Screen uses: a surface about as tall as it is wide is split top and bottom.
        val stacked = DuoScreenPresetGeometry.defaultFor(bounds) == DuoScreenPreset.STACKED_60_40
        val (first, second) = DuoScreenPresetGeometry.split(listOf(share, 1f - share), stacked, bounds)
        return if (swapped) mapOf(PhoneSplitPane.WEB to first, PhoneSplitPane.PHONE_APP to second)
        else mapOf(PhoneSplitPane.PHONE_APP to first, PhoneSplitPane.WEB to second)
    }

    /** A touch inside one pane, in that pane's own coordinates. */
    data class Hit(val pane: PhoneSplitPane, val x: Float, val y: Float)

    /** The pane under a point of the content area; null on the seam and outside every pane. */
    fun hit(rects: Map<PhoneSplitPane, Rect>, x: Float, y: Float): Hit? {
        val (pane, rect) = rects.entries.firstOrNull { it.value.contains(x.toInt(), y.toInt()) && x >= 0f && y >= 0f }
            ?: return null
        return Hit(pane, x - rect.left, y - rect.top)
    }
}
