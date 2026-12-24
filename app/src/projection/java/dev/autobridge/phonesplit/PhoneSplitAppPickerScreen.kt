package dev.autobridge.phonesplit

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import androidx.core.graphics.drawable.toBitmap
import dev.autobridge.R
import dev.autobridge.apps.InstalledApp
import dev.autobridge.apps.InstalledAppRepository
import dev.autobridge.car.CarListPaging
import dev.autobridge.duoscreen.system.DuoScreenProtectedApps

/** The phone's apps as a car list, the current one first. Returns the picked package name. */
class PhoneSplitAppPickerScreen(
    carContext: CarContext,
    private val page: Int = 0
) : Screen(carContext) {
    private companion object {
        const val ICON_PX = 96
    }

    /** Read once: the launcher query is too slow to repeat with every template. */
    private val apps: List<InstalledApp> by lazy {
        val current = PhoneSplitStore.appPackage(carContext)
        InstalledAppRepository.listLaunchableApps(carContext).sortedBy { if (it.packageName == current) 0 else 1 }
    }

    override fun onGetTemplate(): Template {
        val current = PhoneSplitStore.appPackage(carContext)
        val paged = CarListPaging.page(carContext, apps, page)
        val list = ItemList.Builder()
        if (apps.isEmpty()) list.setNoItemsMessage(carContext.getString(dev.autobridge.duoscreen.R.string.duo_pick_empty))
        paged.items.forEach { app -> list.addItem(row(app, app.packageName == current)) }
        if (paged.hasMore) list.addItem(
            Row.Builder().setTitle(carContext.getString(R.string.car_iptv_show_more))
                .setOnClickListener {
                    screenManager.pushForResult(PhoneSplitAppPickerScreen(carContext, page + 1)) { picked ->
                        if (picked != null) finishWith(picked)
                    }
                }
                .build()
        )
        return ListTemplate.Builder()
            .setHeader(
                Header.Builder().setTitle(carContext.getString(R.string.phone_split_pick_title))
                    .setStartHeaderAction(Action.BACK).build()
            )
            .setSingleList(list.build())
            .build()
    }

    private fun row(app: InstalledApp, selected: Boolean): Row {
        val row = Row.Builder().setTitle(app.label).setOnClickListener { finishWith(app.packageName) }
        runCatching {
            carContext.packageManager.getApplicationIcon(app.packageName).toBitmap(ICON_PX, ICON_PX)
        }.getOrNull()?.let { row.setImage(CarIcon.Builder(IconCompat.createWithBitmap(it)).build()) }
        if (selected) row.addText(carContext.getString(dev.autobridge.duoscreen.R.string.duo_pick_current))
        // Said before it is picked: a protected app is black in any screen capture.
        if (DuoScreenProtectedApps.isProtected(app.packageName)) {
            row.addText(carContext.getString(dev.autobridge.duoscreen.R.string.duo_protected_badge))
        }
        return row.build()
    }

    private fun finishWith(picked: Any) {
        setResult(picked)
        screenManager.pop()
    }
}
