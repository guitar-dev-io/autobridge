package dev.autobridge.board

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.car.CarDisplayInfo
import dev.autobridge.i18n.AppLocale
import dev.autobridge.library.HomeSection
import dev.autobridge.obd.Gauge
import dev.autobridge.obd.GaugeCatalog
import dev.autobridge.obd.GaugeLabels
import dev.autobridge.obd.ObdSettings
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.SettingsUi

/** Settings > Widget board: switch the board on and arrange the widgets the car shows. */
class WidgetBoardActivity : Activity() {

    companion object {
        fun intent(context: Context): Intent = Intent(context, WidgetBoardActivity::class.java)

        private const val KEY_SCREEN = "screen"
    }

    private val screens by lazy {
        // The head unit that connected while the app has been running, when there was one.
        val connected = CarDisplayInfo.last?.let { WidgetBoardView.Screen(it.width, it.height, it.dpi) }
        listOfNotNull(connected, WidgetBoardView.Screen(800, 480, 160), WidgetBoardView.Screen(1280, 720, 160))
            .distinctBy { it.width to it.height }
    }
    private var screenIndex = 0
    private var preview: WidgetBoardView? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.autobridge.ui.AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        dev.autobridge.settings.AppearanceStore.refreshPalette(this)
        super.onCreate(savedInstanceState)
        dev.autobridge.settings.ScreenAppearance.applyWindow(this)
        screenIndex = (savedInstanceState?.getInt(KEY_SCREEN) ?: 0).coerceIn(0, screens.size - 1)
        ObdSettings.applyProfile(this)
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_SCREEN, screenIndex)
    }

    private fun render() {
        val body = AutoBridgeDesign.body(this)
        val enabled = BoardStore.enabled(this)
        val density = resources.displayMetrics.density
        fun add(view: View) = body.addView(view, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = (14 * density).toInt()
        })

        val alerts = BoardStore.alerts(this)
        add(SettingsUi.card(this, listOfNotNull(
            SettingsUi.switchRow(
                this, getString(R.string.board_enable), getString(R.string.board_enable_caption), checked = enabled
            ) {
                BoardStore.setEnabled(this, !enabled)
                render()
            },
            if (!enabled) null else SettingsUi.switchRow(
                this, getString(R.string.board_alerts), getString(R.string.board_alerts_caption), checked = alerts
            ) {
                BoardStore.setAlerts(this, !alerts)
                render()
            }
        )))

        preview = null
        if (enabled) {
            val view = WidgetBoardView(this)
            preview = view
            view.screen = screens[screenIndex]
            view.data = BoardDataReader.sample(this)
            view.emptyText = getString(R.string.board_empty_phone)
            view.board = BoardStore.read(this)
            val remove = SettingsUi.valueRow(this, getString(R.string.board_remove), getString(R.string.board_select_first)) {
                removeSelected()
            }
            view.onSelected = { index -> showSelected(remove, view, index) }
            view.onArranged = { BoardStore.save(this, it) }
            add(view)
            add(SettingsUi.captionRow(this, getString(R.string.board_help_title), getString(R.string.board_help)))
            add(SettingsUi.card(this, listOf(
                SettingsUi.valueRow(this, getString(R.string.board_add), "") { chooseWidget() },
                remove,
                SettingsUi.valueRow(this, getString(R.string.board_reset), "") { confirmReset() }
            )))
            add(SettingsUi.card(this, listOf(SettingsUi.segmentRow(
                this, getString(R.string.board_screen),
                screens.indices.map { it to "${screens[it].width} × ${screens[it].height}" },
                screenIndex
            ) {
                screenIndex = it
                view.screen = screens[it]
            })))
        }

        setContentView(
            AutoBridgeDesign.page(
                context = this,
                header = AutoBridgeDesign.header(context = this, title = getString(R.string.board_title), subtitle = null, onBack = { finish() }),
                body = body,
                applyInsets = true
            )
        )
    }

    /** The remove row names the widget it would remove. */
    private fun showSelected(row: View, view: WidgetBoardView, index: Int) {
        val widget = view.board.widgets.getOrNull(index)
        val name = widget?.let { WidgetBoardRenderer(this).title(it) } ?: getString(R.string.board_select_first)
        val labels = (row as? LinearLayout) ?: return
        (0 until labels.childCount)
            .mapNotNull { labels.getChildAt(it) as? android.widget.TextView }
            .getOrNull(1)?.text = name
    }

    private fun removeSelected() {
        val view = preview ?: return
        if (view.selected !in view.board.widgets.indices) return
        val next = view.board.remove(view.selected)
        view.select(-1)
        view.board = next
        BoardStore.save(this, next)
    }

    private fun chooseWidget() {
        val renderer = WidgetBoardRenderer(this)
        pick(R.string.board_add, WidgetType.entries.map { WidgetBoardRenderer.title(this, it) }) { index ->
            val type = WidgetType.entries[index]
            when (type) {
                WidgetType.GAUGE -> {
                    val gauges: List<Gauge> = GaugeCatalog.gauges()
                    pick(R.string.board_widget_gauge, gauges.map { GaugeLabels.text(this, it) }) { add(type, gauges[it].id) }
                }
                WidgetType.SHORTCUT -> {
                    // The board has its own map and gauge widgets.
                    val sections = HomeSection.carSections.filterNot { it == HomeSection.MAP || it == HomeSection.GAUGES }
                    pick(R.string.board_widget_shortcut, sections.map { renderer.title(BoardWidget(type, 0, 0, 1, 1, it.name)) }) {
                        add(type, sections[it].name)
                    }
                }
                else -> add(type, "")
            }
        }
    }

    private fun pick(title: Int, names: List<String>, chosen: (Int) -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(names.toTypedArray()) { _, which -> chosen(which) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun add(type: WidgetType, param: String) {
        val view = preview ?: return
        val next = view.board.add(type, param)
        if (next == null) {
            Toast.makeText(this, R.string.board_full, Toast.LENGTH_LONG).show()
            return
        }
        view.board = next
        view.select(next.widgets.lastIndex)
        BoardStore.save(this, next)
    }

    private fun confirmReset() {
        AlertDialog.Builder(this)
            .setMessage(R.string.board_reset_confirm)
            .setPositiveButton(R.string.board_reset) { _, _ ->
                BoardStore.save(this, WidgetBoard.DEFAULT)
                preview?.let {
                    it.select(-1)
                    it.board = WidgetBoard.DEFAULT
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
