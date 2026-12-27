package dev.autobridge.duoscreen.car

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import dev.autobridge.duoscreen.R
import dev.autobridge.duoscreen.layout.DuoScreenStore
import dev.autobridge.duoscreen.source.DuoPaneSources
import dev.autobridge.duoscreen.system.DuoScreenProtectedApps
import dev.autobridge.duoscreen.system.DuoScreenSelfPane
import dev.autobridge.logging.StructuredLog

/**
 * The Arrange card's "Change app": the phone's launchable apps as a car list, the pane's current
 * one first. Picking one stores it for the pane and goes back; [DuoScreenScreen] applies the
 * stored choice as soon as its surface returns, the same path a choice made on the phone takes.
 *
 * AutoBridge's desktop browser (Linux Chrome or Brave) is offered first when one is installed:
 * it is the one pane target the phone's app list cannot show, since it has no launcher icon.
 */
class DuoScreenAppPickerScreen(
    carContext: CarContext,
    private val paneId: Int
) : Screen(carContext) {
    private companion object {
        const val TAG = "AutoBridgeDuoPicker"
        const val ICON_PX = 96
        const val DEFAULT_LIMIT = 30
    }

    private data class App(val packageName: String, val label: String, val icon: CarIcon?)

    /** Read once: a launcher query and the icons are too slow to repeat on every template. */
    private val apps: List<App> by lazy { loadApps() }

    override fun onGetTemplate(): Template {
        val limit = runCatching {
            carContext.getCarService(ConstraintManager::class.java)
                .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        }.getOrDefault(DEFAULT_LIMIT).coerceAtLeast(1)
        val list = ItemList.Builder()
        val current = DuoScreenStore.packages(carContext).getOrNull(paneId)
        val ordered = apps.sortedBy { if (it.packageName == current) 0 else 1 }.take(limit)
        val own = carContext.packageName
        val desktopRow = DuoScreenSelfPane.desktopAvailable()
        val sources = DuoPaneSources.available()
        if (ordered.isEmpty() && sources.isEmpty() && !desktopRow) list.setNoItemsMessage(carContext.getString(R.string.duo_pick_empty))
        sources.forEach { source ->
            list.addItem(
                Row.Builder()
                    .setTitle(source.label())
                    .apply { if (source.id == current) addText(carContext.getString(R.string.duo_pick_current)) }
                    .apply { source.icon()?.let { setImage(iconOf(it)) } }
                    .setOnClickListener {
                        DuoScreenStore.setPackage(carContext, paneId, source.id)
                        StructuredLog.i(TAG, "Pane $paneId -> ${source.id}")
                        screenManager.pop()
                    }
                    .build()
            )
        }
        if (desktopRow) {
            val selected = current == own && paneId in DuoScreenStore.desktopPanes(carContext)
            list.addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.duo_screen_desktop_pane))
                    .addText(carContext.getString(if (selected) R.string.duo_pick_current else R.string.duo_screen_desktop_pane_caption))
                    .setOnClickListener {
                        DuoScreenStore.setPackage(carContext, paneId, own)
                        DuoScreenStore.setDesktop(carContext, paneId, true)
                        StructuredLog.i(TAG, "Pane $paneId -> desktop browser")
                        screenManager.pop()
                    }
                    .build()
            )
        }
        ordered.take((limit - sources.size - if (desktopRow) 1 else 0).coerceAtLeast(0)).forEach { app ->
            list.addItem(
                Row.Builder()
                    .setTitle(app.label)
                    .apply { app.icon?.let { setImage(it) } }
                    // Said before it is picked: this app's pane would be black on the car.
                    .apply {
                        if (DuoScreenProtectedApps.isProtected(app.packageName)) {
                            addText(carContext.getString(R.string.duo_protected_badge))
                        }
                    }
                    .setOnClickListener {
                        DuoScreenStore.setPackage(carContext, paneId, app.packageName)
                        StructuredLog.i(TAG, "Pane $paneId -> ${app.packageName}")
                        screenManager.pop()
                    }
                    .build()
            )
        }
        return ListTemplate.Builder()
            .setHeader(
                Header.Builder()
                    .setTitle(carContext.getString(R.string.duo_pick_title, paneId + 1))
                    .setStartHeaderAction(Action.BACK)
                    .build()
            )
            .setSingleList(list.build())
            .build()
    }

    private fun loadApps(): List<App> {
        val pm = carContext.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val found = if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        return found
            .mapNotNull { it.activityInfo }
            .distinctBy { it.packageName }
            .filter { it.packageName != carContext.packageName }
            .map { info ->
                App(
                    packageName = info.packageName,
                    label = info.loadLabel(pm).toString(),
                    icon = runCatching { iconOf(info.loadIcon(pm)) }.getOrNull()
                )
            }
            .sortedBy { it.label.lowercase() }
    }

    private fun iconOf(drawable: Drawable): CarIcon {
        val bitmap = Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, ICON_PX, ICON_PX)
        drawable.draw(Canvas(bitmap))
        return CarIcon.Builder(IconCompat.createWithBitmap(bitmap)).build()
    }
}
