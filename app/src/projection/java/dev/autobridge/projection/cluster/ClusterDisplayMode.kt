package dev.autobridge.projection.cluster

import dev.autobridge.R
import dev.autobridge.duoscreen.layout.DuoScreenPreset

/** The pairings offered for the dual display. [second] null: an app the user picks. */
internal enum class ClusterDisplayMode(val label: Int, val first: String, val second: String?) {
    MAP_APP(R.string.cluster_mode_app, ClusterPanes.MAP, null),
    MAP_MEDIA(R.string.cluster_mode_media, ClusterPanes.MAP, ClusterPanes.MEDIA),
    MAP_DASHBOARD(R.string.cluster_mode_dashboard, ClusterPanes.MAP, ClusterPanes.DASHBOARD),
    MAIN_MAP(R.string.cluster_mode_main, ClusterPanes.MAIN, ClusterPanes.MAP);

    val needsPrivileges: Boolean get() = second == null

    companion object {
        /** The same arrangement for a screen turned on its side: columns become rows and back. */
        fun turned(preset: DuoScreenPreset, portrait: Boolean): DuoScreenPreset = when (preset) {
            DuoScreenPreset.EVEN_COLUMNS -> if (portrait) DuoScreenPreset.EVEN_ROWS else preset
            DuoScreenPreset.WIDE_LEFT, DuoScreenPreset.WIDE_RIGHT -> if (portrait) DuoScreenPreset.STACKED_60_40 else preset
            DuoScreenPreset.EVEN_ROWS -> if (portrait) preset else DuoScreenPreset.EVEN_COLUMNS
            DuoScreenPreset.STACKED_60_40 -> if (portrait) preset else DuoScreenPreset.WIDE_LEFT
            DuoScreenPreset.PICTURE_IN_PICTURE -> preset
        }
    }
}
