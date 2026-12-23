package dev.autobridge.obd

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.i18n.AppLocale
import dev.autobridge.profile.ActiveCarProfile
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.dp
import dev.autobridge.ui.AutoBridgeDesign.stack
import dev.autobridge.ui.SettingsUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.min

/**
 * The phone's live gauges: pick the OBD2 adapter, connect, and watch the car.
 *
 * The page is built once and updated in place four times a second, because a rebuild would drop
 * the buttons under a finger. The connection itself ([ObdConnection]) belongs to the process, so
 * leaving this screen does not end it.
 */
class ObdGaugesActivity : Activity() {

    companion object {
        fun intent(context: Context): Intent = Intent(context, ObdGaugesActivity::class.java)
        private const val REQUEST_BLUETOOTH = 41
        private const val TICK_MS = 250L

        private val DIALS = listOf(Gauge.RPM, Gauge.SPEED)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val scope: CoroutineScope = MainScope()
    private var scanJob: Job? = null
    private var pendingAfterPermission: (() -> Unit)? = null

    private var imperial = false
    private var showsTiles = false
    private val dials = HashMap<Gauge, DialView>()
    private val tiles = HashMap<Gauge, Tile>()
    private var adapterTitle: TextView? = null
    private var statusLine: TextView? = null
    private var connectButton: TextView? = null

    private val accent get() = AutoBridgeDesign.ACCENT

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.autobridge.ui.AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        dev.autobridge.settings.AppearanceStore.refreshPalette(this)
        super.onCreate(savedInstanceState)
        dev.autobridge.settings.ScreenAppearance.applyWindow(this)
        // Gauges are glanced at; the screen sleeping under them would defeat the point.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onResume() {
        super.onResume()
        render()
        autoConnectIfAsked()
        PhoneCompass.start(this, this)
        handler.post(tick)
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        PhoneCompass.stop(this)
        super.onPause()
    }

    override fun onDestroy() {
        scanJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, TICK_MS)
        }
    }

    // ---- Page ---------------------------------------------------------------------------------

    private fun phoneTiles(): List<Gauge> {
        val compass = PhoneCompass.isAvailable(this)
        return GaugePages.phone(ObdSettings.pages(this)).filter { it !in DIALS && (compass || it != Gauge.COMPASS) }
    }

    private fun render() {
        ObdSettings.applyProfile(this)
        imperial = ObdSettings.imperial(this)
        dials.clear()
        tiles.clear()
        val body = AutoBridgeDesign.body(this)

        body.stack(AutoBridgeDesign.sectionLabel(this, getString(R.string.obd_section_adapter)), gap = 2)
        body.stack(connectionCard())
        val demo = ObdConnection.state.value.demo

        val gaugesTitle = getString(R.string.obd_title) + if (demo) " • " + getString(R.string.obd_demo_badge) else ""
        body.stack(AutoBridgeDesign.sectionLabel(this, gaugesTitle), gap = 2)
        val dialRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((index, gauge) in DIALS.withIndex()) {
            val dial = DialView(this, GaugeLabels.text(this, gauge))
            dials[gauge] = dial
            dialRow.addView(dial, LinearLayout.LayoutParams(0, dp(170), 1f).apply {
                if (index == 0) marginEnd = dp(8)
            })
        }
        body.stack(dialRow)

        // A dozen empty tiles say nothing: they come with the connection, a line stands in until then.
        showsTiles = ObdConnection.isRunning
        if (!showsTiles) body.stack(TextView(this).apply {
            text = getString(R.string.obd_more_when_connected, phoneTiles().size)
            textSize = 13.5f
            gravity = Gravity.CENTER
            setTextColor(AutoBridgeDesign.TEXT_MUTED)
            setPadding(dp(8), dp(4), dp(8), 0)
        })
        for (pair in (if (showsTiles) phoneTiles() else emptyList()).chunked(2)) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for ((index, gauge) in pair.withIndex()) {
                val tile = Tile(this, GaugeLabels.text(this, gauge))
                tiles[gauge] = tile
                row.addView(tile.view, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (index == 0) marginEnd = dp(8)
                })
            }
            if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(8) })
            body.stack(row)
        }

        body.stack(SettingsUi.group(this, getString(R.string.obd_section_vehicle), vehicleRows()))
        body.stack(SettingsUi.group(this, getString(R.string.obd_section_check), checkRows()))
        body.stack(SettingsUi.group(this, getString(R.string.obd_section_display), displayRows()))
        body.stack(SettingsUi.group(this, getString(R.string.obd_section_connection), connectionRows(demo)))

        AutoBridgeDesign.showPage(
            this,
            AutoBridgeDesign.page(
                context = this,
                header = AutoBridgeDesign.header(
                    context = this,
                    title = getString(R.string.obd_title),
                    subtitle = getString(R.string.obd_subtitle),
                    onBack = { finish() }
                ),
                body = body
            )
        )
        refresh()
    }

    /** The car the readings belong to: its profile, what it is, and the gauge set that suits it. */
    private fun vehicleRows(): List<View> = buildList {
        val profile = ActiveCarProfile.custom
        add(settingsRow(
            R.string.car_profiles_title,
            profile?.let { getString(R.string.obd_car_profile_own, it.name) } ?: getString(R.string.obd_car_profile_shared),
            R.drawable.ic_menu_person
        ) { startActivity(Intent(this@ObdGaugesActivity, dev.autobridge.profile.CarProfilesActivity::class.java)) })
        val car = ObdSettings.vehicle(this@ObdGaugesActivity)
        val caption = car?.let { listOfNotNull(it.label, it.engine).joinToString(" · ") } ?: getString(R.string.obd_car_not_chosen)
        add(settingsRow(R.string.obd_car, caption, R.drawable.ic_tile_car) { if (car == null) chooseMake() else editCar(car) })
        val gaugeSet = ObdSettings.profile(this@ObdGaugesActivity)
        add(settingsRow(R.string.obd_transmission, profileName(gaugeSet), R.drawable.ic_tile_gauge) { chooseProfile(gaugeSet) })
    }

    private fun checkRows(): List<View> = listOf(
        settingsRow(R.string.obd_dtc_title, getString(R.string.obd_dtc_row_caption), R.drawable.ic_menu_diagnostics) {
            startActivity(ObdDtcActivity.intent(this))
        },
        switch(R.string.obd_dtc_alerts, R.string.obd_dtc_alerts_caption, R.drawable.ic_browser_warning, ObdSettings.dtcAlerts(this)) {
            ObdSettings.setDtcAlerts(this, it)
        },
        settingsRow(R.string.obdt_title, getString(R.string.obdt_row_caption), R.drawable.ic_car_maintenance) {
            startActivity(ObdToolsActivity.intent(this))
        }
    )

    private fun displayRows(): List<View> = listOf(
        settingsRow(R.string.obd_layout_row, getString(R.string.obd_layout_row_caption), R.drawable.ic_menu_grid) {
            startActivity(ObdLayoutActivity.intent(this))
        },
        SettingsUi.segmentRow(
            this, getString(R.string.obd_imperial),
            listOf(false to getString(R.string.obd_unit_metric), true to getString(R.string.obd_unit_imperial)), imperial
        ) {
            ObdSettings.setImperial(this, it)
            render()
        }
    )

    private fun connectionRows(demo: Boolean): List<View> = listOf(
        switch(R.string.obd_auto, R.string.obd_auto_caption, R.drawable.ic_menu_autostart, ObdSettings.autoConnect(this)) {
            ObdSettings.setAutoConnect(this, it)
        },
        switch(R.string.obd_demo, if (demo) R.string.obd_status_demo else R.string.obd_demo_caption, R.drawable.ic_browser_play, demo) {
            if (it) ObdConnection.startDemo(this) else ObdConnection.stop()
        },
        settingsRow(R.string.obd_diag, getString(R.string.obd_diag_caption), R.drawable.ic_menu_log) { showDiagnostics() }
    )

    private fun settingsRow(title: Int, caption: String, icon: Int, onClick: () -> Unit): View =
        SettingsUi.row(this, getString(title), caption, icon, accent, onClick)

    private fun switch(title: Int, caption: Int, icon: Int, on: Boolean, set: (Boolean) -> Unit): View =
        SettingsUi.switchRow(this, getString(title), getString(caption), icon, accent, on) {
            set(!on)
            render()
        }

    private fun connectionCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = AutoBridgeDesign.surface(this@ObdGaugesActivity, AutoBridgeDesign.SURFACE, 16)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        adapterTitle = TextView(this).apply {
            textSize = 16f
            setTextColor(AutoBridgeDesign.TEXT)
            typeface = Typeface.DEFAULT_BOLD
        }
        statusLine = TextView(this).apply {
            textSize = 13f
            setTextColor(AutoBridgeDesign.TEXT_MUTED)
        }
        card.addView(adapterTitle)
        card.addView(statusLine, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        if (ObdSettings.adapter(this) == null && !ObdConnection.isRunning) {
            // Nothing to connect, change or reconnect yet: the one step there is.
            connectButton = null
            card.addView(
                button(primary = true, label = getString(R.string.obd_choose_adapter)) { chooseAdapter() },
                LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(12) }
            )
            return card
        }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        connectButton = button(primary = true) { toggleConnection() }
        buttons.addView(connectButton, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) })
        buttons.addView(
            button(primary = false, label = getString(R.string.obd_change_adapter)) { chooseAdapter() },
            LinearLayout.LayoutParams(0, dp(44), 1f)
        )
        card.addView(buttons, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        // Drops the link and opens it again: for an adapter that stopped answering, or one that was
        // switched off and on again, without choosing it a second time.
        card.addView(
            button(primary = false, label = getString(R.string.obd_reconnect)) { reconnect() },
            LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(8) }
        )
        return card
    }

    private fun button(primary: Boolean, label: String = "", onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 14f
        gravity = Gravity.CENTER
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(if (primary) AutoBridgeDesign.INK else AutoBridgeDesign.TEXT)
        background = AutoBridgeDesign.tappable(
            this@ObdGaugesActivity,
            if (primary) accent else AutoBridgeDesign.INK,
            12,
            accent
        )
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    // ---- Live values --------------------------------------------------------------------------

    private fun refresh() {
        // The link can start or stop on its own; the page then gains or loses its tiles.
        if (showsTiles != ObdConnection.isRunning) return render()
        val now = SystemClock.elapsedRealtime()
        val telemetry = PhoneCompass.addTo(ObdConnection.telemetry.value)
        for ((gauge, dial) in dials) {
            val value = telemetry.value(gauge, now)
            if (value == null) {
                dial.show(null, "—", GaugeFormat.unit(gauge, imperial), AutoBridgeDesign.TEXT_MUTED)
            } else {
                val spec = GaugeSpec.of(gauge)
                dial.show(
                    spec.fraction(value),
                    GaugeFormat.text(gauge, value, imperial),
                    GaugeFormat.unit(gauge, imperial),
                    zoneColor(spec.zone(value))
                )
            }
        }
        for ((gauge, tile) in tiles) {
            val value = telemetry.value(gauge, now)
            if (value == null) {
                tile.show("—", GaugeFormat.unit(gauge, imperial), AutoBridgeDesign.TEXT_MUTED)
            } else {
                val spec = GaugeSpec.of(gauge)
                val color = if (spec.zones != null) zoneColor(spec.zone(value)) else AutoBridgeDesign.TEXT
                tile.show(GaugeFormat.text(gauge, value, imperial), GaugeFormat.unit(gauge, imperial), color)
            }
        }

        val adapter = ObdSettings.adapter(this)
        val state = ObdConnection.state.value
        adapterTitle?.text = if (state.demo) getString(R.string.obd_demo)
            else ObdAdapterMatcher.display(adapter?.name) ?: getString(R.string.obd_no_adapter)
        statusLine?.text = statusText(state)
        connectButton?.text = getString(if (ObdConnection.isRunning) R.string.obd_disconnect else R.string.obd_connect)
    }

    private fun statusText(state: ObdState): String = when (state.status) {
        ObdState.Status.IDLE -> getString(if (state.message == ObdConnection.GAVE_UP) R.string.obd_status_gave_up else R.string.obd_status_idle)
        ObdState.Status.CONNECTING -> getString(R.string.obd_status_connecting)
        ObdState.Status.INITIALIZING -> getString(R.string.obd_status_init)
        ObdState.Status.LIVE -> if (state.demo) getString(R.string.obd_status_demo) else state.protocol?.let { getString(R.string.obd_status_live_protocol, it) }
            ?: getString(R.string.obd_status_live)
        ObdState.Status.RETRYING -> getString(R.string.obd_status_retry, state.message.orEmpty())
    }

    private fun zoneColor(zone: Zone): Int = ZoneColors.of(zone)

    // ---- Connecting ---------------------------------------------------------------------------

    private fun toggleConnection() {
        if (ObdConnection.isRunning) {
            ObdConnection.stop()
            render() // The demo's labels go with it.
            return
        }
        connect()
    }

    private fun connect() {
        val adapter = ObdSettings.adapter(this) ?: return chooseAdapter()
        withBluetooth {
            ObdConnection.start(this, adapter, ObdSettings.profile(this))
            refresh()
        }
    }

    private fun reconnect() {
        if (ObdSettings.adapter(this) == null) return chooseAdapter()
        ObdConnection.stop()
        render()
        connect()
    }

    private fun autoConnectIfAsked() {
        ObdConnection.startIfWanted(this)
    }

    /** Runs [action] once Bluetooth is allowed, asking first when it is not. */
    private fun withBluetooth(action: () -> Unit) {
        val missing = ObdPermissions.missing(this)
        if (missing.isEmpty()) {
            action()
            return
        }
        pendingAfterPermission = action
        Toast.makeText(this, R.string.obd_permission_needed, Toast.LENGTH_LONG).show()
        requestPermissions(missing.toTypedArray(), REQUEST_BLUETOOTH)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_BLUETOOTH) return
        val action = pendingAfterPermission
        pendingAfterPermission = null
        if (action != null && grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            action()
        }
    }

    /** The adapter's recent conversation, so a missing reading can be explained (and copied to share). */
    private fun showDiagnostics() {
        val text = ObdLog.snapshot(getString(R.string.obd_diag_enhanced), getString(R.string.obd_diag_recent))
        val view = TextView(this).apply {
            this.text = text
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val scroll = android.widget.ScrollView(this).apply { addView(view) }
        AlertDialog.Builder(this, dev.autobridge.settings.ScreenAppearance.dialogTheme())
            .setTitle(R.string.obd_diag)
            .setView(scroll)
            .setPositiveButton(R.string.obd_diag_copy) { _, _ ->
                val clipboard = getSystemService(android.content.ClipboardManager::class.java)
                clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("OBD", text))
            }
            .setNegativeButton(R.string.obd_diag_close, null)
            .show()
    }

    private fun profileName(profile: dev.autobridge.obd.profile.VehicleProfile): String =
        if (profile.verified) profile.name else profile.name + " • " + getString(R.string.obd_profile_unverified)

    private fun chooseProfile(current: dev.autobridge.obd.profile.VehicleProfile) {
        val options = dev.autobridge.obd.profile.BuiltInProfiles.all
        val labels = options.map { (if (it.id == current.id) "● " else "   ") + profileName(it) }
        AlertDialog.Builder(this, dev.autobridge.settings.ScreenAppearance.dialogTheme())
            .setTitle(R.string.obd_transmission)
            .setItems(labels.toTypedArray()) { _, index ->
                ObdSettings.setProfileId(this, options[index].id)
                restartConnection()
                render()
            }
            .show()
    }

    /** The running connection chose what to ask the car at start; restart it to apply a new profile. */
    private fun restartConnection() {
        if (!ObdConnection.isRunning) return
        if (ObdConnection.state.value.demo) return ObdConnection.startDemo(this)
        ObdConnection.stop()
        connect()
    }

    // ---- The car: make, then year, model and engine ---------------------------------------------

    /** The chosen car's parts, so one of them can be changed without going through the others. */
    private fun editCar(car: Vehicle) {
        val year = car.year
        val model = car.model
        val open = getString(R.string.obd_car_not_chosen)
        val parts = buildList<Pair<String, () -> Unit>> {
            add("${getString(R.string.obd_car_make)}: ${car.make}" to { chooseMake() })
            add("${getString(R.string.obd_car_year)}: ${year ?: open}" to { chooseYear(car) })
            if (year != null) add("${getString(R.string.obd_car_model)}: ${model ?: open}" to { chooseModel(car, year) })
            if (year != null && model != null) {
                add("${getString(R.string.obd_car_engine)}: ${car.engine ?: open}" to { chooseEngine(car, year, model) })
            }
        }
        AlertDialog.Builder(this, dev.autobridge.settings.ScreenAppearance.dialogTheme())
            .setTitle(R.string.obd_car)
            .setItems(parts.map { it.first }.toTypedArray()) { _, index -> parts[index].second() }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun saveCar(car: Vehicle?) {
        val before = ObdSettings.profileId(this)
        ObdSettings.setVehicle(this, car)
        if (ObdSettings.profileId(this) != before) restartConnection()
        render()
    }

    private fun chooseMake() {
        val current = ObdSettings.vehicle(this)
        pick(R.string.obd_car_make, VehicleCatalog.get(this).makes, current?.make, typed = true, clear = { saveCar(null) }) { make ->
            if (make == current?.make) return@pick chooseYear(current)
            Vehicle(make).let { saveCar(it); chooseYear(it) }
        }
    }

    private fun chooseYear(car: Vehicle) {
        val years = VehicleCatalog.get(this).years(car.make).map { it.toString() }
        pick(R.string.obd_car_year, years, car.year?.toString(), typed = false, clear = null) { text ->
            val year = text.toInt()
            // Another year may be another generation, so the model and engine are asked again.
            val next = if (year == car.year) car else car.copy(year = year, model = null, engine = null)
            saveCar(next)
            chooseModel(next, year)
        }
    }

    private fun chooseModel(car: Vehicle, year: Int) {
        pick(R.string.obd_car_model, VehicleCatalog.get(this).models(car.make, year), car.model, typed = true, clear = null) { model ->
            val next = if (model == car.model) car else car.copy(model = model, engine = null)
            saveCar(next)
            chooseEngine(next, year, model)
        }
    }

    private fun chooseEngine(car: Vehicle, year: Int, model: String) {
        pick(
            R.string.obd_car_engine, VehicleCatalog.get(this).engines(car.make, year, model), car.engine, typed = true,
            clear = { saveCar(car.copy(engine = null)) }
        ) { saveCar(car.copy(engine = it)) }
    }

    /** One step: a list to tap, with "not in the list" to type a name and [clear] to leave it open. */
    private fun pick(title: Int, options: List<String>, current: String?, typed: Boolean, clear: (() -> Unit)?, onPick: (String) -> Unit) {
        val rows = ArrayList<Pair<String, () -> Unit>>()
        if (clear != null) rows += "   " + getString(R.string.obd_car_unknown) to clear
        if (typed) rows += "   " + getString(R.string.obd_car_type) to { typeName(title, options, onPick) }
        options.forEach { option -> rows += (if (option == current) "● " else "   ") + option to { onPick(option) } }
        val dialog = AlertDialog.Builder(this, dev.autobridge.settings.ScreenAppearance.dialogTheme())
            .setTitle(title)
            .setItems(rows.map { it.first }.toTypedArray()) { _, index -> rows[index].second() }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
        val at = options.indexOf(current)
        if (at > 0) dialog.listView?.setSelection(rows.size - options.size + at)
    }

    private fun typeName(title: Int, options: List<String>, onPick: (String) -> Unit) {
        val field = android.widget.EditText(this).apply {
            isSingleLine = true
            filters = arrayOf(android.text.InputFilter.LengthFilter(Vehicle.MAX_TEXT))
        }
        AlertDialog.Builder(this, dev.autobridge.settings.ScreenAppearance.dialogTheme())
            .setTitle(title)
            .setView(field)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val text = field.text.toString().trim()
                // A name the list has after all is taken as the list spells it.
                if (text.isNotEmpty()) onPick(options.firstOrNull { it.equals(text, ignoreCase = true) } ?: text)
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun chooseAdapter(showAll: Boolean = false) {
        withBluetooth { showScanDialog(showAll) }
    }

    private fun showScanDialog(showAll: Boolean) {
        val found = ArrayList<AdapterHit>()
        val labels = ArrayList<String>()
        val list = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        val builder = AlertDialog.Builder(this, dev.autobridge.settings.ScreenAppearance.dialogTheme())
            .setTitle(R.string.obd_scanning)
            .setAdapter(list) { _, index -> found.getOrNull(index)?.let { chosen(it) } }
            .setNegativeButton(R.string.action_cancel, null)
        if (!showAll) builder.setNeutralButton(R.string.obd_show_all) { _, _ -> showScanDialog(true) }
        val dialog = builder.create()
        dialog.setOnDismissListener { scanJob?.cancel() }
        dialog.show()

        // Paired adapters first: they are listed even when they are not advertising right now.
        ObdScanner.paired(this).filter { showAll || it.likely }.forEach { hit ->
            found.add(hit)
            labels.add("${ObdAdapterMatcher.display(hit.name) ?: hit.address}   ${getString(R.string.obd_paired)}")
        }
        list.notifyDataSetChanged()

        scanJob?.cancel()
        scanJob = scope.launch {
            try {
                ObdScanner.scan(this@ObdGaugesActivity).collect { hit ->
                    if (!showAll && !hit.likely) return@collect
                    if (found.any { it.address == hit.address }) return@collect
                    found.add(hit)
                    labels.add("${ObdAdapterMatcher.display(hit.name) ?: hit.address}   ${hit.rssi} dBm")
                    list.notifyDataSetChanged()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                dialog.dismiss()
                Toast.makeText(
                    this@ObdGaugesActivity,
                    getString(R.string.obd_scan_failed, e.message.orEmpty()),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun chosen(hit: AdapterHit) {
        ObdConnection.stop()
        ObdSettings.setAdapter(this, ObdSettings.Adapter(hit.address, hit.name ?: hit.address))
        render()
        connect()
    }

    // ---- Views --------------------------------------------------------------------------------

    /** A small card: the name on top, the value large, the unit beside it. */
    private class Tile(context: Context, name: String) {
        private val value = TextView(context).apply {
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(AutoBridgeDesign.TEXT)
        }
        private val unit = TextView(context).apply {
            textSize = 13f
            setTextColor(AutoBridgeDesign.TEXT_MUTED)
        }
        val view: View = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = AutoBridgeDesign.surface(context, AutoBridgeDesign.SURFACE, 14)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            addView(TextView(context).apply {
                text = name
                textSize = 13f
                maxLines = 1
                setTextColor(AutoBridgeDesign.TEXT_MUTED)
            })
            val line = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
            }
            line.addView(value)
            line.addView(unit, LinearLayout.LayoutParams(-2, -2).apply {
                marginStart = context.dp(4)
                bottomMargin = context.dp(4)
            })
            addView(line)
        }

        fun show(text: String, unitText: String, color: Int) {
            value.text = text
            value.setTextColor(color)
            unit.text = unitText
        }
    }

    /** A 270 degree dial: the coloured arc grows with the value, the number sits in the middle. */
    private class DialView(context: Context, private val name: String) : View(context) {
        private var fraction: Float? = null
        private var valueText = "—"
        private var unitText = ""
        private var color = AutoBridgeDesign.TEXT_MUTED

        private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            color = AutoBridgeDesign.tint(AutoBridgeDesign.TEXT_MUTED, 0.25f)
        }
        private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val number = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        private val caption = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            color = AutoBridgeDesign.TEXT_MUTED
        }
        private val box = RectF()

        init {
            background = AutoBridgeDesign.surface(context, AutoBridgeDesign.SURFACE, 16)
        }

        fun show(fraction: Float?, text: String, unit: String, color: Int) {
            if (this.fraction == fraction && valueText == text && unitText == unit && this.color == color) return
            this.fraction = fraction
            valueText = text
            unitText = unit
            this.color = color
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val size = min(width, height).toFloat()
            val stroke = size * 0.075f
            val pad = stroke
            box.set(
                (width - size) / 2f + pad, (height - size) / 2f + pad,
                (width + size) / 2f - pad, (height + size) / 2f - pad,
            )
            track.strokeWidth = stroke
            arc.strokeWidth = stroke
            arc.color = color
            canvas.drawArc(box, 135f, 270f, false, track)
            fraction?.let { canvas.drawArc(box, 135f, 270f * it, false, arc) }

            number.color = color
            number.textSize = size * 0.24f
            val centerX = width / 2f
            val centerY = height / 2f
            canvas.drawText(valueText, centerX, centerY + number.textSize * 0.15f, number)
            caption.textSize = size * 0.09f
            canvas.drawText(unitText, centerX, centerY + number.textSize * 0.15f + caption.textSize * 1.5f, caption)
            canvas.drawText(name, centerX, height - stroke * 0.6f, caption)
        }
    }
}
