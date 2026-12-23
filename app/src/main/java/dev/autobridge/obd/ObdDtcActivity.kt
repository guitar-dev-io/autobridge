package dev.autobridge.obd

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.i18n.AppLocale
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.dp
import dev.autobridge.ui.AutoBridgeDesign.stack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/**
 * Trouble codes: read what the control units have stored and what is pending, and clear them after
 * a repair. Clearing needs the adapter live and an explicit confirmation, because it also resets
 * the readiness monitors an inspection looks at. Reading and clearing are the only things done
 * here; nothing is written to a control unit's memory beyond the standard "clear codes" request.
 */
class ObdDtcActivity : Activity() {

    companion object {
        fun intent(context: Context): Intent = Intent(context, ObdDtcActivity::class.java)
    }

    private val scope: CoroutineScope = MainScope()
    private var job: Job? = null
    private var results: LinearLayout? = null
    private var hasCodes = false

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

    override fun onDestroy() {
        job?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun render() {
        val body = AutoBridgeDesign.body(this)
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(button(true, R.string.obd_dtc_read) { read() }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) })
        buttons.addView(button(false, R.string.obd_dtc_clear) { confirmClear() }, LinearLayout.LayoutParams(0, dp(44), 1f))
        body.stack(buttons, gap = 12)

        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        results = container
        body.stack(container)
        AutoBridgeDesign.showPage(
            this,
            AutoBridgeDesign.page(
                context = this,
                header = AutoBridgeDesign.header(
                    context = this,
                    title = getString(R.string.obd_dtc_title),
                    subtitle = getString(R.string.obd_dtc_subtitle),
                    onBack = { finish() }
                ),
                body = body
            )
        )
        // Opening the page reads straight away when the car is connected, so the answer is there
        // without a tap; a page opened with nothing connected just says so.
        read()
    }

    private fun button(primary: Boolean, label: Int, onClick: () -> Unit): TextView = TextView(this).apply {
        setText(label)
        textSize = 14f
        gravity = Gravity.CENTER
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(if (primary) AutoBridgeDesign.INK else AutoBridgeDesign.TEXT)
        background = AutoBridgeDesign.tappable(
            this@ObdDtcActivity, if (primary) accent else AutoBridgeDesign.INK, 12, accent
        )
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun message(text: String) {
        val box = results ?: return
        box.removeAllViews()
        box.addView(TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(AutoBridgeDesign.TEXT_MUTED)
            setPadding(dp(6), dp(8), dp(6), dp(8))
        })
    }

    private fun read() {
        job?.cancel()
        if (!ObdConnection.isRunning || ObdConnection.state.value.status != ObdState.Status.LIVE) {
            hasCodes = false
            message(getString(R.string.obd_dtc_connect_first))
            return
        }
        message(getString(R.string.obd_dtc_reading))
        job = scope.launch {
            try {
                val report = ObdConnection.readDtcs(full = true)
                if (report == null) message(getString(R.string.obd_dtc_connect_first)) else show(report)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message(getString(R.string.obd_dtc_read_failed))
            }
        }
    }

    private fun show(report: ObdConnection.DtcReport) {
        val box = results ?: return
        box.removeAllViews()
        hasCodes = report.stored.isNotEmpty() || report.pending.isNotEmpty()
        if (ObdConnection.state.value.demo) note(box, R.string.obd_status_demo)
        summary(box, report)
        section(box, R.string.obd_dtc_stored, R.string.obd_dtc_stored_note, report.stored, report.car)
        section(box, R.string.obd_dtc_pending, R.string.obd_dtc_pending_note, report.pending, report.car)
        if (report.permanent.isNotEmpty()) {
            section(box, R.string.obd_dtc_permanent, R.string.obd_dtc_permanent_note, report.permanent, report.car)
        }
        legend(box)
    }

    /** The answer at a glance: the most serious level found, and whether the warning light is on. */
    private fun summary(box: LinearLayout, report: ObdConnection.DtcReport) {
        val codes = (report.stored + report.pending).distinct()
        val levels = codes.map { DtcSeverity.of(this, it, report.car) }
        val worst = levels.minOrNull()
        val light = when (report.checkEngine) {
            true -> R.string.obd_dtc_light_on
            false -> R.string.obd_dtc_light_off
            null -> null
        }?.let(::getString)
        // No answer is not the same as no codes, so it is never shown in green.
        val unanswered = worst == null && !report.storedAnswered
        val headline = when {
            unanswered -> getString(R.string.obd_dtc_read_failed)
            worst == null -> getString(R.string.obd_dtc_summary_clear)
            else -> getString(worst.title) + " • " + resources.getQuantityString(R.plurals.obd_dtc_count, codes.size, codes.size)
        }
        box.stack(
            AutoBridgeDesign.contentRow(
                context = this,
                title = headline,
                subtitle = listOfNotNull(worst?.let { getString(it.advice) }, light).joinToString("\n"),
                accent = worst?.color ?: if (unanswered) AutoBridgeDesign.TEXT_MUTED else ZoneColors.NORMAL,
                badgeText = worst?.symbol ?: if (unanswered) "?" else "✓",
                subtitleMaxLines = 3,
                onClick = {}
            )
        )
    }

    /** What the marks and the letters mean, always at the foot of the page. */
    private fun legend(box: LinearLayout) {
        box.stack(AutoBridgeDesign.sectionLabel(this, getString(R.string.obd_dtc_legend)), gap = 2)
        for (level in DtcSeverity.entries) {
            box.stack(
                AutoBridgeDesign.contentRow(
                    context = this,
                    title = getString(level.title),
                    subtitle = getString(level.advice),
                    accent = level.color,
                    badgeText = level.symbol,
                    subtitleMaxLines = 2,
                    onClick = {}
                )
            )
        }
        note(box, R.string.obd_dtc_legend_letters)
    }

    private fun note(box: LinearLayout, textId: Int) = box.stack(
        TextView(this).apply {
            text = getString(textId)
            textSize = 12f
            setTextColor(AutoBridgeDesign.TEXT_MUTED)
            setPadding(dp(6), dp(4), dp(6), 0)
        }
    )

    private fun section(box: LinearLayout, title: Int, about: Int, codes: List<String>, car: Vehicle?) {
        box.stack(AutoBridgeDesign.sectionLabel(this, getString(title)), gap = 2)
        if (codes.isEmpty()) return note(box, R.string.obd_dtc_none)
        note(box, about)
        for ((code, info) in codes.map { it to DtcDatabase.lookup(this, it, car) }.sortedBy { DtcSeverity.of(it.second) }) {
            val level = DtcSeverity.of(info)
            box.stack(
                AutoBridgeDesign.contentRow(
                    context = this,
                    title = "$code • ${getString(level.title)}",
                    subtitle = (info?.description ?: getString(R.string.obd_dtc_lookup)) + "\n" + family(code, car),
                    accent = level.color,
                    badgeText = level.symbol,
                    subtitleMaxLines = 4,
                    onClick = { details(code, info, car, getString(title) + ": " + getString(about)) }
                )
            )
        }
    }

    /** "Powertrain • Generic code": the part of the car, and whose code it is. */
    private fun family(code: String, car: Vehicle?): String {
        val dtc = Dtc(code, pending = false)
        val system = getString(
            when (dtc.system) {
                DtcSystem.POWERTRAIN -> R.string.obd_dtc_system_powertrain
                DtcSystem.CHASSIS -> R.string.obd_dtc_system_chassis
                DtcSystem.BODY -> R.string.obd_dtc_system_body
                DtcSystem.NETWORK -> R.string.obd_dtc_system_network
            }
        )
        val owner = when {
            dtc.generic -> getString(R.string.obd_dtc_generic)
            car != null -> getString(R.string.obd_dtc_make, car.make)
            else -> getString(R.string.obd_dtc_maker)
        }
        return "$system • $owner"
    }

    private fun details(code: String, info: DtcInfo?, car: Vehicle?, state: String) {
        val level = DtcSeverity.of(info)
        val text = listOf(
            info?.description ?: getString(R.string.obd_dtc_lookup),
            "[${level.symbol}] ${getString(level.title)}: ${getString(level.advice)}",
            family(code, car),
            state,
        ).joinToString("\n\n")
        AlertDialog.Builder(this, dev.autobridge.settings.ScreenAppearance.dialogTheme())
            .setTitle(code)
            .setMessage(text)
            .setPositiveButton(R.string.obd_dtc_search) { _, _ -> search(code, car) }
            .setNegativeButton(R.string.obd_diag_close, null)
            .show()
    }

    /** Only on a tap: the code and the chosen car go to the web search, nothing else. */
    private fun search(code: String, car: Vehicle?) {
        val words = listOfNotNull(code, car?.make, car?.model, car?.year?.toString()).joinToString(" ")
        val uri = android.net.Uri.parse("https://www.google.com/search?q=" + android.net.Uri.encode(words))
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
            .onFailure { Toast.makeText(this, R.string.obd_dtc_search_failed, Toast.LENGTH_SHORT).show() }
    }

    private fun confirmClear() {
        if (!ObdConnection.isRunning || ObdConnection.state.value.status != ObdState.Status.LIVE) {
            Toast.makeText(this, R.string.obd_dtc_connect_first, Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this, dev.autobridge.settings.ScreenAppearance.dialogTheme())
            .setTitle(R.string.obd_dtc_clear_title)
            .setMessage(R.string.obd_dtc_clear_body)
            .setPositiveButton(R.string.obd_dtc_clear) { _, _ -> clear() }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun clear() {
        job?.cancel()
        job = scope.launch {
            try {
                val ok = ObdConnection.clearDtcs()
                val text = if (ok == true) R.string.obd_dtc_cleared else R.string.obd_dtc_clear_failed
                Toast.makeText(this@ObdDtcActivity, text, Toast.LENGTH_SHORT).show()
                if (ok == true) read()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(this@ObdDtcActivity, R.string.obd_dtc_clear_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }
}
