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
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.i18n.AppLocale
import dev.autobridge.obd.VehiclePicker.Step
import dev.autobridge.profile.ActiveCarProfile
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.dp
import dev.autobridge.ui.AutoBridgeDesign.stack
import dev.autobridge.ui.ListSheet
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
        add(settingsRow(R.string.obd_car, caption, R.drawable.ic_tile_car) { if (car == null) pickStep(Step.MAKE, null) else editCar(car) })
        val gaugeSet = ObdSettings.profile(this@ObdGaugesActivity)
        val how = when {
            gaugeSet.id != GaugeCar.suggested(car) -> R.string.obd_profile_by_hand
            car == null -> R.string.obd_profile_auto_later
            else -> R.string.obd_profile_auto
        }
        val setCaption = profileName(gaugeSet) + "\n" + getString(how)
        add(settingsRow(R.string.obd_transmission, setCaption, R.drawable.ic_tile_gauge) { chooseProfile(gaugeSet) })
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
        val rows = options.map { option ->
            ListSheet.Item(
                option.name,
                if (option.verified) "" else getString(R.string.obd_profile_unverified),
                ListSheet.Mark.ONE,
                selected = option.id == current.id
            ) {
                ObdSettings.setProfileId(this, option.id)
                restartConnection()
                render()
            }
        }
        ListSheet(this, getString(R.string.obd_transmission), getString(R.string.obd_profile_hint)).items(rows).show()
    }

    /** The running connection chose what to ask the car at start; restart it to apply a new profile. */
    private fun restartConnection() {
        if (!ObdConnection.isRunning) return
        if (ObdConnection.state.value.demo) return ObdConnection.startDemo(this)
        ObdConnection.stop()
        connect()
    }

    // ---- The car: make, then year, model and engine ---------------------------------------------

    /** The chosen car's parts, so one of them can be changed without going through the ones before. */
    private fun editCar(car: Vehicle) {
        val open = getString(R.string.obd_car_not_chosen)
        fun part(step: Step, value: String?) = ListSheet.Item(stepName(step), value ?: open) {
            // A model needs a year and an engine needs a model: ask for the missing one first.
            pickStep(
                when {
                    step > Step.YEAR && car.year == null -> Step.YEAR
                    step > Step.MODEL && car.model == null -> Step.MODEL
                    else -> step
                },
                car
            )
        }
        ListSheet(this, getString(R.string.obd_car), getString(R.string.obd_car_used_for)).items(
            listOf(
                part(Step.MAKE, car.make),
                part(Step.YEAR, car.year?.toString()),
                part(Step.MODEL, car.model),
                part(Step.ENGINE, car.engine)
            )
        ).show()
    }

    private fun stepName(step: Step): String = getString(
        when (step) {
            Step.MAKE -> R.string.obd_car_make
            Step.YEAR -> R.string.obd_car_year
            Step.MODEL -> R.string.obd_car_model
            Step.ENGINE -> R.string.obd_car_engine
        }
    )

    private fun saveCar(car: Vehicle?) {
        val before = ObdSettings.profile(this)
        ObdSettings.setVehicle(this, car)
        val after = ObdSettings.profile(this)
        if (after.id != before.id) {
            Toast.makeText(this, getString(R.string.obd_profile_changed, after.name), Toast.LENGTH_LONG).show()
            restartConnection()
        }
        render()
    }

    /**
     * One step of the choice, on [draft], the car as answered so far. An answer leads to the next
     * step; the car is saved after the last one, or when a step is left open. Closing saves nothing.
     */
    private fun pickStep(step: Step, draft: Vehicle?) {
        val catalog = VehicleCatalog.get(this)
        val year = draft?.year
        val model = draft?.model
        val options: List<String>
        val current: String?
        when (step) {
            Step.MAKE -> { options = catalog.makes; current = draft?.make }
            Step.YEAR -> { options = catalog.years(draft!!.make).map { it.toString() }; current = year?.toString() }
            Step.MODEL -> { options = catalog.models(draft!!.make, year!!); current = model }
            Step.ENGINE -> { options = catalog.engines(draft!!.make, year!!, model!!); current = draft.engine }
        }
        fun answer(text: String) {
            when (step) {
                Step.MAKE -> pickStep(Step.YEAR, VehiclePicker.withMake(draft, text))
                Step.YEAR -> pickStep(Step.MODEL, VehiclePicker.withYear(draft!!, text.toInt()))
                Step.MODEL -> pickStep(Step.ENGINE, VehiclePicker.withModel(draft!!, text))
                Step.ENGINE -> saveCar(draft!!.copy(engine = text))
            }
        }
        val typed = step != Step.YEAR
        fun rows(query: String): List<ListSheet.Item> {
            val text = query.trim().take(Vehicle.MAX_TEXT)
            val found = VehiclePicker.search(options, text).map { option ->
                ListSheet.Item(option, mark = ListSheet.Mark.ONE, selected = option == current) { answer(option) }
            }
            if (text.isEmpty()) {
                val open = ListSheet.Item(getString(R.string.obd_car_unknown)) { saveCar(VehiclePicker.leftOpen(draft, step)) }
                val type = ListSheet.Item(getString(R.string.obd_car_type)) { typeName(stepName(step), options, ::answer) }
                return listOfNotNull(open, type.takeIf { typed }) + found
            }
            if (!typed || options.any { it.equals(text, ignoreCase = true) }) return found
            return found + ListSheet.Item(getString(R.string.obd_car_use_typed, text)) { answer(text) }
        }
        val soFar = listOfNotNull(
            draft?.make.takeIf { step > Step.MAKE },
            year?.toString().takeIf { step > Step.YEAR },
            model.takeIf { step > Step.MODEL }
        ).joinToString(" · ")
        val caption = when {
            options.isEmpty() -> listOf(soFar, getString(R.string.obd_car_none_listed)).joinToString("\n")
            step == Step.MAKE -> getString(R.string.obd_car_used_for)
            else -> soFar
        }
        val title = getString(R.string.obd_car_step, stepName(step), step.ordinal + 1, Step.entries.size)
        val sheet = ListSheet(this, title, caption).items(rows(""))
        if (options.size >= VehiclePicker.SEARCH_FROM) sheet.search(
            getString(R.string.obd_car_search),
            if (step == Step.YEAR) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT,
            ::rows
        )
        if (step != Step.MAKE) sheet.button(getString(R.string.obd_car_back)) { pickStep(Step.entries[step.ordinal - 1], draft) }
        sheet.show()
    }

    private fun typeName(title: String, options: List<String>, onPick: (String) -> Unit) {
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
        val rows = ArrayList<ListSheet.Item>()
        val sheet = ListSheet(this, getString(R.string.obd_scanning))
        fun add(hit: AdapterHit, note: String) {
            found.add(hit)
            rows += ListSheet.Item(ObdAdapterMatcher.display(hit.name) ?: hit.address, note) { chosen(hit) }
            sheet.items(rows)
        }
        if (!showAll) sheet.button(getString(R.string.obd_show_all)) { showScanDialog(true) }

        // Paired adapters first: they are listed even when they are not advertising right now.
        ObdScanner.paired(this).filter { showAll || it.likely }.forEach { add(it, getString(R.string.obd_paired)) }
        sheet.show()

        scanJob?.cancel()
        val job = scope.launch {
            try {
                ObdScanner.scan(this@ObdGaugesActivity).collect { hit ->
                    if (!showAll && !hit.likely) return@collect
                    if (found.any { it.address == hit.address }) return@collect
                    add(hit, "${hit.rssi} dBm")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sheet.dismiss()
                Toast.makeText(
                    this@ObdGaugesActivity,
                    getString(R.string.obd_scan_failed, e.message.orEmpty()),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        scanJob = job
        // This sheet's own scan: "show all" has started the next one by the time this is told.
        sheet.onDismiss { job.cancel() }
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
