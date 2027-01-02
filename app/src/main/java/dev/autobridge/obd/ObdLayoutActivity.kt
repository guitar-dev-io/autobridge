package dev.autobridge.obd

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.car.GaugePreviewView
import dev.autobridge.i18n.AppLocale
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.dp
import dev.autobridge.ui.AutoBridgeDesign.stack
import dev.autobridge.ui.ListSheet

/**
 * Where the car's gauge pages are arranged: how many there are, the shape of each and which gauge
 * sits in which place. The car screen reads the saved pages every frame, so a change here shows on
 * the head unit straight away, with no reconnect.
 *
 * Every edit goes through [GaugePages], which keeps a page's gauges matched to its layout, so an
 * odd sequence of taps cannot leave the car with a page it cannot draw.
 */
class ObdLayoutActivity : Activity() {

    companion object {
        fun intent(context: Context): Intent = Intent(context, ObdLayoutActivity::class.java)
    }

    private val accent get() = AutoBridgeDesign.ACCENT

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.autobridge.ui.AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        dev.autobridge.settings.AppearanceStore.refreshPalette(this)
        super.onCreate(savedInstanceState)
        dev.autobridge.settings.ScreenAppearance.applyWindow(this)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        val pages = ObdSettings.pages(this)
        val style = ObdSettings.style(this)
        val body = AutoBridgeDesign.body(this)

        body.stack(previewCard(pages, style))

        pages.forEachIndexed { index, page ->
            body.stack(
                AutoBridgeDesign.contentRow(
                    context = this,
                    title = getString(R.string.obd_layout_page, (index + 1).toString()),
                    subtitle = getString(layoutName(page.layout)) + " • " +
                        page.gauges.joinToString(", ") { GaugeLabels.text(this, it) },
                    accent = accent,
                    badgeText = (index + 1).toString(),
                    subtitleMaxLines = 2,
                    onClick = { editPage(index) }
                )
            )
        }
        if (pages.size < GaugePages.MAX_PAGES) {
            body.stack(
                AutoBridgeDesign.contentRow(
                    context = this,
                    title = getString(R.string.obd_layout_add),
                    subtitle = getString(R.string.obd_layout_add_caption, GaugePages.MAX_PAGES.toString()),
                    accent = AutoBridgeDesign.TEXT_MUTED,
                    badgeText = "+",
                    onClick = {
                        save(pages + GaugePages.fit(PageLayout.TILES4, unusedGauges(pages)))
                    }
                )
            )
        }
        body.stack(
            AutoBridgeDesign.contentRow(
                context = this,
                title = getString(R.string.obd_layout_reset),
                subtitle = getString(R.string.obd_layout_reset_caption),
                accent = AutoBridgeDesign.TEXT_MUTED,
                badgeText = "↻",
                onClick = { save(GaugePages.defaults()) }
            )
        )

        body.stack(AutoBridgeDesign.sectionLabel(this, getString(R.string.obd_look_section)), gap = 2)
        body.stack(
            choiceRow(R.string.obd_look_dial, dialName(style.dial), R.drawable.ic_tile_gauge) {
                choose(R.string.obd_look_dial, DialStyle.entries, style.dial, ::dialName) {
                    ObdSettings.setStyle(this, style.copy(dial = it))
                }
            }
        )
        body.stack(
            choiceRow(R.string.obd_look_tile, tileName(style.tile), R.drawable.ic_menu_grid) {
                choose(R.string.obd_look_tile, TileStyle.entries, style.tile, ::tileName) {
                    ObdSettings.setStyle(this, style.copy(tile = it))
                }
            }
        )
        body.stack(
            choiceRow(R.string.obd_look_color, colorName(style.color), R.drawable.ic_menu_palette) {
                choose(R.string.obd_look_color, ColorMode.entries, style.color, ::colorName) {
                    ObdSettings.setStyle(this, style.copy(color = it))
                }
            }
        )
        body.stack(
            choiceRow(R.string.obd_look_size, sizeName(style.size), R.drawable.ic_menu_scale) {
                choose(R.string.obd_look_size, TextSize.entries, style.size, ::sizeName) {
                    ObdSettings.setStyle(this, style.copy(size = it))
                }
            }
        )
        body.stack(
            TextView(this).apply {
                setText(R.string.obd_look_caption)
                textSize = 13f
                setTextColor(AutoBridgeDesign.TEXT_MUTED)
                setPadding(dp(6), dp(2), dp(6), 0)
            }
        )

        AutoBridgeDesign.showPage(
            this,
            AutoBridgeDesign.page(
                context = this,
                header = AutoBridgeDesign.header(
                    context = this,
                    title = getString(R.string.obd_layout_title),
                    subtitle = getString(R.string.obd_layout_subtitle),
                    onBack = { finish() }
                ),
                body = body
            )
        )
    }

    /** Gauges no page shows yet, so a new page starts with something new. */
    private fun unusedGauges(pages: List<GaugePage>): List<Gauge> {
        val shown = pages.flatMap { it.gauges }.toSet()
        return GaugeCatalog.gauges().filter { it !in shown }
    }

    private fun save(pages: List<GaugePage>) {
        ObdSettings.setPages(this, pages)
        render()
    }

    private fun editPage(index: Int) {
        val pages = ObdSettings.pages(this)
        val page = pages.getOrNull(index) ?: return
        val actions = ArrayList<Pair<String, () -> Unit>>()

        actions += getString(R.string.obd_layout_change, getString(layoutName(page.layout))) to {
            chooseLayout(index, page)
        }
        page.gauges.forEachIndexed { slot, gauge ->
            val name = GaugeLabels.text(this, gauge)
            val label = when (page.layout.slots[slot]) {
                CellKind.DIAL -> getString(R.string.obd_layout_slot_dial, (slot + 1).toString(), name)
                CellKind.TILE -> getString(R.string.obd_layout_slot_tile, (slot + 1).toString(), name)
            }
            actions += label to { chooseGauge(index, page, slot) }
        }
        if (index > 0) actions += getString(R.string.obd_layout_up) to { save(move(pages, index, index - 1)) }
        if (index < pages.lastIndex) actions += getString(R.string.obd_layout_down) to { save(move(pages, index, index + 1)) }
        val delete = getString(R.string.obd_layout_delete)
        actions += delete to {
            if (pages.size <= 1) {
                Toast.makeText(this, R.string.obd_layout_last, Toast.LENGTH_SHORT).show()
            } else {
                save(pages.filterIndexed { i, _ -> i != index })
            }
        }

        ListSheet.menu(this, getString(R.string.obd_layout_page, (index + 1).toString()), actions, danger = delete)
    }

    private fun move(pages: List<GaugePage>, from: Int, to: Int): List<GaugePage> =
        pages.toMutableList().also { it.add(to, it.removeAt(from)) }

    private fun chooseLayout(index: Int, page: GaugePage) {
        ListSheet.choose(
            this, getString(R.string.obd_layout_pick_layout), PageLayout.entries, page.layout,
            label = { getString(layoutName(it)) }
        ) { layout ->
            replace(index, GaugePages.withLayout(page, layout))
            editPage(index)
        }
    }

    private fun chooseGauge(index: Int, page: GaugePage, slot: Int) {
        val options = (GaugeCatalog.gauges() + page.gauges).distinct()
        ListSheet.choose(
            this, getString(R.string.obd_layout_pick_gauge), options, page.gauges[slot],
            label = { GaugeLabels.text(this, it) },
            caption = { if (ObdConnection.isUnreported(it)) getString(R.string.obd_layout_unreported) else "" }
        ) { gauge ->
            replace(index, GaugePages.withGauge(page, slot, gauge))
            editPage(index)
        }
    }

    private fun replace(index: Int, page: GaugePage) {
        val pages = ObdSettings.pages(this).toMutableList()
        if (index in pages.indices) pages[index] = page
        ObdSettings.setPages(this, pages)
        render()
    }

    /** The car's page as the head unit will draw it, with ‹ › for the dial look and the page. */
    private var previewIndex = 0

    private fun previewCard(pages: List<GaugePage>, style: GaugeStyle): View {
        val view = GaugePreviewView(this)
        val index = previewIndex.coerceIn(0, pages.size - 1)
        view.page = pages[index]
        view.pageIndex = index
        view.pageCount = pages.size
        view.style = style
        view.imperial = ObdSettings.imperial(this)
        view.setOnClickListener { showPage(index + 1, pages.size) }
        view.contentDescription = getString(R.string.obd_preview_hint)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(view, LinearLayout.LayoutParams(-1, dp(250)))
            // The arrows save the look, as the list below does: the car follows each press.
            addView(
                stepper(
                    "${dialName(style.dial)} (${style.dial.ordinal + 1}/${DialStyle.entries.size})",
                    R.string.obd_preview_previous_style, R.string.obd_preview_next_style,
                ) { step ->
                    ObdSettings.setStyle(this@ObdLayoutActivity, style.stepped(step))
                    render()
                }
            )
            if (pages.size > 1) {
                addView(
                    stepper(
                        getString(R.string.car_gauges_page_n, (index + 1).toString(), pages.size.toString()),
                        R.string.obd_preview_previous_page, R.string.obd_preview_next_page,
                    ) { step -> showPage(index + step, pages.size) }
                )
            }
        }
    }

    private fun showPage(index: Int, count: Int) {
        previewIndex = index.mod(count)
        render()
    }

    /** `‹ name ›`; [onStep] gets -1 or +1. */
    private fun stepper(label: String, previous: Int, next: Int, onStep: (Int) -> Unit): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
            fun arrow(symbol: String, description: Int, step: Int) =
                AutoBridgeDesign.pill(this@ObdLayoutActivity, symbol) { onStep(step) }.apply {
                    contentDescription = getString(description)
                    (this as TextView).textSize = 22f
                    minimumWidth = dp(64)
                    minimumHeight = dp(48)
                }
            addView(arrow("❮", previous, -1))
            addView(
                TextView(this@ObdLayoutActivity).apply {
                    text = label
                    textSize = 15f
                    gravity = Gravity.CENTER
                    setTextColor(AutoBridgeDesign.TEXT)
                },
                LinearLayout.LayoutParams(0, -2, 1f)
            )
            addView(arrow("❯", next, 1))
        }

    /** A setting that names its current value on the right and opens a themed list on tap. */
    private fun choiceRow(title: Int, value: String, icon: Int, onClick: () -> Unit): View =
        AutoBridgeDesign.contentRow(
            context = this,
            title = getString(title),
            subtitle = value,
            accent = accent,
            badgeIcon = icon,
            onClick = onClick
        )

    private fun <T> choose(title: Int, options: List<T>, current: T, name: (T) -> String, onPick: (T) -> Unit) {
        ListSheet.choose(this, getString(title), options, current, name) {
            onPick(it)
            render()
        }
    }

    private fun dialName(style: DialStyle): String = GaugeLabels.text(this, style)

    private fun tileName(style: TileStyle): String = getString(
        when (style) {
            TileStyle.BAR -> R.string.obd_tile_bar
            TileStyle.STRIPE -> R.string.obd_tile_stripe
            TileStyle.PLAIN -> R.string.obd_tile_plain
            TileStyle.SEGMENTS -> R.string.obd_dial_segments
            TileStyle.RING -> R.string.obd_dial_ring
            TileStyle.FILL -> R.string.obd_tile_fill
            TileStyle.SPORT -> R.string.obd_dial_sport
        }
    )

    private fun colorName(mode: ColorMode): String = getString(
        when (mode) {
            ColorMode.ZONES -> R.string.obd_color_zones
            ColorMode.ACCENT -> R.string.obd_color_accent
            ColorMode.MONO -> R.string.obd_color_mono
        }
    )

    private fun sizeName(size: TextSize): String = getString(
        when (size) {
            TextSize.SMALL -> R.string.obd_size_small
            TextSize.NORMAL -> R.string.obd_size_normal
            TextSize.LARGE -> R.string.obd_size_large
        }
    )

    private fun layoutName(layout: PageLayout): Int = when (layout) {
        PageLayout.DASH -> R.string.obd_pl_dash
        PageLayout.DIAL1 -> R.string.obd_pl_dial1
        PageLayout.DIALS2 -> R.string.obd_pl_dials2
        PageLayout.DIALS3 -> R.string.obd_pl_dials3
        PageLayout.DIALS2_TILES3 -> R.string.obd_pl_dials2_tiles3
        PageLayout.DIAL1_TILES4 -> R.string.obd_pl_dial1_tiles4
        PageLayout.TILES4 -> R.string.obd_pl_tiles4
        PageLayout.TILES6 -> R.string.obd_pl_tiles6
        PageLayout.TILES8 -> R.string.obd_pl_tiles8
    }
}
