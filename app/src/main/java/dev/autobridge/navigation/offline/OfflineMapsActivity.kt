package dev.autobridge.navigation.offline

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.text.format.Formatter
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.i18n.AppLocale
import dev.autobridge.navigation.route.LocationFeed
import dev.autobridge.navigation.route.NativeNavigation
import dev.autobridge.navigation.route.RouteConfig
import dev.autobridge.navigation.route.RouteSettings
import dev.autobridge.navigation.route.RoutingMode
import dev.autobridge.navigation.route.ValhallaRoutingProvider
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.dp
import dev.autobridge.ui.SettingsUi
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Offline maps: which regions are on the phone, and downloading, updating and deleting them. */
class OfflineMapsActivity : Activity() {
    private val scope = MainScope()
    private var watch: Job? = null
    private var filter = ""
    private var page: LinearLayout? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.autobridge.ui.AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        dev.autobridge.settings.AppearanceStore.refreshPalette(this)
        super.onCreate(savedInstanceState)
        dev.autobridge.settings.ScreenAppearance.applyWindow(this)
        val body = AutoBridgeDesign.body(this)
        page = body
        // The search box stays out of the part that is rebuilt, so typing keeps its focus.
        val search = AutoBridgeDesign.searchField(this, getString(R.string.offline_search), "") {
            filter = it.trim()
            render()
        }
        setContentView(AutoBridgeDesign.page(
            context = this,
            header = AutoBridgeDesign.header(context = this, title = getString(R.string.offline_title), subtitle = null, onBack = { finish() }),
            pinned = listOf(search),
            body = body,
            applyInsets = true
        ))
        if (savedInstanceState == null) refresh()
    }

    override fun onStart() {
        super.onStart()
        watch = scope.launch { combine(OfflineRegions.state, RouteSettings.config) { _, _ -> }.collect { render() } }
    }

    override fun onStop() {
        watch?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun refresh() = OfflineRegions.refresh(NativeNavigation.http)

    /** What the choice above it means. */
    private fun note(text: String) = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(AutoBridgeDesign.TEXT_MUTED)
        setPadding(dp(16), dp(12), dp(16), dp(12))
    }

    private fun size(bytes: Long) = Formatter.formatShortFileSize(this, bytes)

    private fun render() {
        val body = page ?: return
        val config = RouteSettings.current()
        val state = OfflineRegions.state.value
        body.removeAllViews()
        fun add(view: View) = body.addView(view, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
        fun action(title: String, value: String = "", onClick: () -> Unit) = SettingsUi.valueRow(this, title, value, onClick = onClick)

        add(SettingsUi.card(this, listOfNotNull(
            SettingsUi.captionRow(this, getString(R.string.offline_now), OfflineStatus.here(this, LocationFeed.fix.value?.point)),
            SettingsUi.captionRow(this, getString(R.string.offline_storage), getString(R.string.offline_storage_value,
                size(state.usedBytes), size(noBackupFilesDir.usableSpace))),
            action(getString(R.string.offline_update_all), state.updates.size.toString()) { OfflineRegions.updateAll() }
                .takeIf { state.updates.any { it.key !in state.work } },
        )))

        val language = resources.configuration.locales[0].language
        val regions = state.catalog?.regions.orEmpty()
        val shown = regions.filter { region -> filter.isEmpty() || region.names.values.any { it.contains(filter, ignoreCase = true) } }
        fun touched(region: OfflineRegion) = state.installed.any { it.regionId == region.id } || region.packages.any { it.key in state.work }
        val mine = shown.filter(::touched)
        // Installed from a list that no longer has them: still there, and still deletable.
        val orphans = state.installed.filter { have -> regions.none { it.id == have.regionId } }
        if (mine.isNotEmpty() || orphans.isNotEmpty()) add(SettingsUi.group(this, getString(R.string.offline_on_phone),
            mine.map { row(it, state, language) } + orphans.map { have ->
                SettingsUi.captionRow(this, have.regionId, "${kind(have.kind)} · ${size(have.bytes)}").apply {
                    setOnClickListener { confirmDelete(have.regionId, have.regionId, have.kind) }
                }
            }))
        shown.filterNot(::touched).groupBy { it.group }.forEach { (group, list) ->
            add(SettingsUi.group(this, group.ifEmpty { getString(R.string.offline_available) }, list.map { row(it, state, language) }))
        }
        when {
            config.catalogUrl.isEmpty() -> add(SettingsUi.card(this, listOf(
                SettingsUi.captionRow(this, getString(R.string.offline_no_server), getString(R.string.offline_no_server_caption)))))
            state.loading && regions.isEmpty() -> add(SettingsUi.card(this, listOf(
                SettingsUi.captionRow(this, getString(R.string.offline_loading), ""))))
            state.catalogFailed -> add(SettingsUi.card(this, listOf(
                SettingsUi.captionRow(this, getString(R.string.offline_catalog_failed), getString(R.string.offline_catalog_failed_caption)))))
        }

        add(SettingsUi.group(this, getString(R.string.route_settings), listOf(
            SettingsUi.segmentRow(this, getString(R.string.offline_mode), listOf(
                RoutingMode.AUTO to getString(R.string.offline_mode_auto),
                RoutingMode.OFFLINE_ONLY to getString(R.string.offline_mode_offline),
                RoutingMode.ONLINE_ONLY to getString(R.string.offline_mode_online)
            ), config.routingMode) { mode -> change { it.copy(routingMode = mode) } },
            note(getString(when (config.routingMode) {
                RoutingMode.AUTO -> R.string.offline_mode_auto_caption
                RoutingMode.OFFLINE_ONLY -> R.string.offline_mode_offline_caption
                RoutingMode.ONLINE_ONLY -> R.string.offline_mode_online_caption
            })),
            SettingsUi.switchRow(this, getString(R.string.offline_use_map), getString(R.string.offline_use_map_caption), checked = config.offlineMap) {
                change { it.copy(offlineMap = !it.offlineMap) }
            },
            SettingsUi.switchRow(this, getString(R.string.offline_wifi_only), getString(R.string.offline_wifi_only_caption), checked = config.wifiOnly) {
                change { it.copy(wifiOnly = !it.wifiOnly) }
            },
            action(getString(R.string.offline_server), ValhallaRoutingProvider.hostOf(config.catalogUrl) ?: getString(R.string.route_not_set)) { editServer(config) },
            action(getString(R.string.offline_refresh)) { refresh() },
            action(getString(R.string.offline_check), when {
                state.checking -> getString(R.string.offline_checking)
                state.damaged == null -> ""
                state.damaged.isEmpty() -> getString(R.string.offline_check_ok)
                else -> getString(R.string.offline_check_bad, state.damaged.size)
            }) { OfflineRegions.check() }
        )))
        state.catalog?.attribution?.takeIf { it.isNotEmpty() }?.let {
            add(SettingsUi.card(this, listOf(SettingsUi.captionRow(this, getString(R.string.offline_data), it))))
        }
    }

    private fun kind(kind: PackageKind) = getString(if (kind == PackageKind.ROUTING) R.string.offline_roads else R.string.offline_map)

    private fun row(region: OfflineRegion, state: OfflineState, language: String): View =
        SettingsUi.captionRow(this, region.name(language), region.packages.joinToString("\n") { "${kind(it.kind)} · ${status(it, state)}" }).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener { choose(region, language) }
        }

    private fun status(item: RegionPackage, state: OfflineState): String {
        val have = state.installed(item.regionId, item.kind)
        return when (val work = state.work[item.key]) {
            PackageWork.Queued -> getString(R.string.offline_queued)
            is PackageWork.Running -> getString(R.string.offline_running, work.percent, size(work.done), size(work.total))
            PackageWork.Installing -> getString(R.string.offline_installing)
            is PackageWork.Paused -> getString(R.string.offline_paused, size(work.done), size(work.total))
            PackageWork.WaitingForWifi -> getString(R.string.offline_waiting_wifi)
            is PackageWork.Failed -> getString(when (work.error) {
                DownloadError.NETWORK -> R.string.offline_error_network
                DownloadError.SERVER -> R.string.offline_error_server
                DownloadError.NO_SPACE -> R.string.offline_error_space
                DownloadError.CHECKSUM -> R.string.offline_error_checksum
                DownloadError.INSTALL -> R.string.offline_error_install
            })
            null -> when {
                have == null -> size(item.bytes)
                item.kind == PackageKind.ROUTING && state.damaged?.contains(item.regionId) == true -> getString(R.string.offline_damaged)
                have.version != item.version -> getString(R.string.offline_status_update)
                else -> "${getString(R.string.offline_status_ready)} · ${size(have.bytes)}"
            }
        }
    }

    /** Everything that can be done with a region now, as one list. */
    private fun choose(region: OfflineRegion, language: String) {
        val state = OfflineRegions.state.value
        val rows = mutableListOf<Pair<String, () -> Unit>>()
        val missing = region.packages.filter { state.installed(it.regionId, it.kind) == null && it.key !in state.work }
        if (missing.size > 1) rows += getString(R.string.offline_get_all, size(missing.sumOf { it.bytes })) to { missing.forEach { OfflineRegions.download(region, it) } }
        region.packages.forEach { item ->
            val name = kind(item.kind)
            val have = state.installed(item.regionId, item.kind)
            when (state.work[item.key]) {
                PackageWork.Queued, is PackageWork.Running, PackageWork.WaitingForWifi, PackageWork.Installing -> {
                    rows += "${getString(R.string.offline_pause)} · $name" to { OfflineRegions.pause(item) }
                    rows += "${getString(R.string.route_cancel)} · $name" to { OfflineRegions.cancel(item) }
                }
                is PackageWork.Paused, is PackageWork.Failed -> {
                    rows += "${getString(R.string.offline_resume)} · $name" to { OfflineRegions.download(region, item) }
                    rows += "${getString(R.string.route_cancel)} · $name" to { OfflineRegions.cancel(item) }
                }
                null -> when {
                    have == null -> rows += getString(R.string.offline_get, name, size(item.bytes)) to { OfflineRegions.download(region, item) }
                    have.version != item.version -> rows += "${getString(R.string.offline_update)} · $name" to { OfflineRegions.updateAll() }
                    state.damaged?.contains(item.regionId) == true && item.kind == PackageKind.ROUTING ->
                        rows += getString(R.string.offline_get, name, size(item.bytes)) to { OfflineRegions.download(region, item) }
                }
            }
            if (have != null) rows += "${getString(R.string.offline_delete)} · $name" to { confirmDelete(region.name(language), region.id, item.kind) }
        }
        AlertDialog.Builder(this).setTitle(region.name(language))
            .setItems(rows.map { it.first }.toTypedArray()) { _, which -> rows[which].second() }
            .show()
    }

    private fun confirmDelete(name: String, regionId: String, kind: PackageKind) {
        AlertDialog.Builder(this)
            .setTitle(name)
            .setMessage(getString(R.string.offline_delete_confirm, kind(kind)))
            .setPositiveButton(R.string.offline_delete) { _, _ -> OfflineRegions.delete(regionId, kind) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun editServer(config: RouteConfig) {
        val input = EditText(this).apply {
            setText(config.catalogUrl)
            hint = "https://…/catalog.json"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        AlertDialog.Builder(this).setTitle(R.string.offline_server).setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val url = input.text.toString().trim()
                if (url.isNotEmpty() && ValhallaRoutingProvider.hostOf(url) == null) {
                    Toast.makeText(this, R.string.route_endpoint_invalid, Toast.LENGTH_LONG).show()
                } else {
                    change { it.copy(catalogUrl = url) }
                    refresh()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun change(transform: (RouteConfig) -> RouteConfig) = RouteSettings.update(this, transform)

    companion object {
        fun intent(context: Context) = Intent(context, OfflineMapsActivity::class.java)
    }
}
