package dev.autobridge.duoscreen.phone

import android.content.Context
import android.content.Intent
import dev.autobridge.duoscreen.R
import dev.autobridge.duoscreen.layout.DuoScreenStore
import dev.autobridge.duoscreen.source.DuoPaneSources
import dev.autobridge.duoscreen.system.DuoScreenSelfPane

/**
 * What a pane can show, for a host that is a window and so can put up an ordinary list. The same
 * choices, stored the same way, as the car library's [dev.autobridge.duoscreen.car.DuoScreenAppPickerScreen].
 */
class PaneChoice(val label: String, private val pick: () -> Unit) {
    fun choose() = pick()

    companion object {
        /** Asks the package manager for every launcher app's name: call it off the main thread. */
        fun all(context: Context, paneId: Int): List<PaneChoice> {
            val own = context.packageName
            val sources = DuoPaneSources.available().map { source ->
                PaneChoice(source.label()) { DuoScreenStore.setPackage(context, paneId, source.id) }
            }
            val desktop = if (!DuoScreenSelfPane.desktopAvailable()) emptyList() else listOf(
                PaneChoice(context.getString(R.string.duo_screen_desktop_pane)) {
                    DuoScreenStore.setPackage(context, paneId, own)
                    DuoScreenStore.setDesktop(context, paneId, true)
                }
            )
            val pm = context.packageManager
            @Suppress("DEPRECATION")
            val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .mapNotNull { it.activityInfo }
                .distinctBy { it.packageName }
                .filter { it.packageName != own }
                .map { info ->
                    PaneChoice(info.loadLabel(pm).toString()) { DuoScreenStore.setPackage(context, paneId, info.packageName) }
                }
                .sortedBy { it.label.lowercase() }
            return sources + desktop + apps
        }
    }
}
