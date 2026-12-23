package dev.autobridge.display

import androidx.annotation.StringRes
import dev.autobridge.R
import dev.autobridge.input.ShizukuInputBackend

/**
 * Pipeline and screen-off capability model.
 *
 * `OWN_CONTENT` remains a dedicated app-display marker and is intentionally unavailable. The
 * privileged panel-off capability is separate: it can turn only the physical panel off through a
 * Shizuku/root-style backend while AUTO_MIRROR or SELF_DRAWN continues using the existing source.
 */
object ScreenOffController {
    enum class PipelineMode {
        /** Current default: OS zero-copy mirror of the physical display. */
        AUTO_MIRROR,

        /** ImageReader + Canvas output; transform/FPS are app-controlled. */
        SELF_DRAWN,

        /** Dedicated own-content virtual display; not implemented in this build. */
        OWN_CONTENT
    }

    @Volatile
    var pipelineMode: PipelineMode = PipelineMode.AUTO_MIRROR

    fun isAvailable(mode: PipelineMode = pipelineMode): Boolean =
        mode != PipelineMode.OWN_CONTENT

    /** Only a dedicated own-content display can make the source independent of panel power. */
    fun survivesScreenOff(mode: PipelineMode = pipelineMode): Boolean =
        mode == PipelineMode.OWN_CONTENT

    /** True only after the connected Shizuku user service passes its reflection capability probe. */
    fun panelOffAvailable(): Boolean = ShizukuInputBackend.isPanelPowerAvailable

    fun panelOffStatusLabel(): String = if (panelOffAvailable()) {
        "privileged panel-off ready (Shizuku/root; opt-in)"
    } else {
        "privileged panel-off unavailable; public dim fallback"
    }

    /** Human-readable explanation for the selected mirror pipeline. */
    @StringRes
    fun statusRes(mode: PipelineMode = pipelineMode): Int = when (mode) {
        PipelineMode.AUTO_MIRROR ->
            if (panelOffAvailable()) {
                R.string.mirror_off_status_auto_panel
            } else {
                R.string.mirror_off_status_auto
            }
        PipelineMode.SELF_DRAWN ->
            if (panelOffAvailable()) {
                R.string.mirror_off_status_drawn_panel
            } else {
                R.string.mirror_off_status_drawn
            }
        PipelineMode.OWN_CONTENT ->
            R.string.mirror_off_status_own
    }
}
