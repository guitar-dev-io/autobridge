package dev.autobridge.legacylink

import android.app.Activity
import android.app.AlertDialog
import android.app.Presentation
import android.content.Context
import android.content.Intent
import android.hardware.input.InputManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRouter2
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.audio.AudioRoute
import dev.autobridge.audio.AudioRouteKind
import dev.autobridge.i18n.AppLocale
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.stack
import dev.autobridge.ui.AppFonts
import dev.autobridge.ui.SettingsUi
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Settings > Car & Connection > LegacyLink. Every status line is read from Android when drawn. */
class LegacyLinkSettingsActivity : Activity() {

    companion object {
        private const val EXTRA_CONNECT = "connect"
        private const val STATE_ADVANCED = "advanced"
        private const val GAP = 14
        /** Dots per inch from the smallest text to the largest; 0 follows the display. */
        private val DENSITIES = listOf(0, 140, 160, 200, 240, 320)

        fun intent(context: Context, connect: Boolean = false): Intent =
            Intent(context, LegacyLinkSettingsActivity::class.java)
                .putExtra(EXTRA_CONNECT, connect)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private var scope = MainScope()
    private var releaseBack: () -> Unit = {}
    /** Only on a phone that will not open an activity on the display; lives as long as this screen. */
    private var presentation: Presentation? = null
    private var presentationStage: LegacyStage? = null
    private var advanced = false

    private val inputListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = render()
        override fun onInputDeviceRemoved(deviceId: Int) = render()
        override fun onInputDeviceChanged(deviceId: Int) = render()
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.autobridge.ui.AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        dev.autobridge.settings.AppearanceStore.refreshPalette(this)
        super.onCreate(savedInstanceState)
        dev.autobridge.settings.ScreenAppearance.applyWindow(this)
        advanced = savedInstanceState?.getBoolean(STATE_ADVANCED) == true
        releaseBack = dev.autobridge.ui.SystemBack.register(this) { finish() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_ADVANCED, advanced)
    }

    override fun onResume() {
        super.onResume()
        scope = MainScope()
        getSystemService(InputManager::class.java)?.registerInputDeviceListener(inputListener, Handler(Looper.getMainLooper()))
        LegacyLink.refresh()
        scope.launch { LegacyLink.status.collect { render() } }
        if (intent.getBooleanExtra(EXTRA_CONNECT, false)) {
            intent.removeExtra(EXTRA_CONNECT)
            connect()
        }
    }

    override fun onPause() {
        scope.cancel()
        getSystemService(InputManager::class.java)?.unregisterInputDeviceListener(inputListener)
        super.onPause()
    }

    override fun onDestroy() {
        dismissPresentation()
        releaseBack()
        super.onDestroy()
    }

    private fun save(change: (LegacyLinkConfig) -> LegacyLinkConfig) {
        LegacyLink.update(this, change(LegacyLink.config))
        if (!LegacyLink.config.active) dismissPresentation()
        presentationStage?.rebuild()
        render()
    }

    private fun connect() {
        val status = LegacyLink.status.value as? LinkStatus.Detected ?: return
        if (LegacyLink.reconnect(this)) return
        val probe = Intent(this, LegacyDisplayActivity::class.java)
        if (!LegacyLink.canLaunchOn(this, status.displayId, probe)) showPresentation(status.displayId)
    }

    private fun showPresentation(displayId: Int) {
        val display = LegacyLink.display(this, displayId) ?: return
        dismissPresentation()
        val shown = Presentation(this, display)
        val stage = LegacyStage(shown.context, canOpenScreens = false)
        shown.setContentView(stage)
        shown.setOnDismissListener { stage.release() }
        runCatching { shown.show() }
            .onSuccess {
                stage.start()
                presentation = shown
                presentationStage = stage
                Toast.makeText(this, R.string.legacy_presentation_fallback, Toast.LENGTH_LONG).show()
            }
            .onFailure { Toast.makeText(this, R.string.legacy_connect_failed, Toast.LENGTH_LONG).show() }
    }

    private fun dismissPresentation() {
        presentation?.dismiss()
        presentation = null
        presentationStage = null
    }

    private fun render() {
        if (isFinishing) return
        val config = LegacyLink.config
        val body = AutoBridgeDesign.body(this)
        body.stack(hero(LegacyLink.status.value), GAP)
        if (config.active) {
            body.stack(SettingsUi.card(this, listOf(
                SettingsUi.switchRow(this, getString(R.string.legacy_enable), getString(R.string.legacy_enable_caption), checked = true) {
                    save { it.copy(enabled = false) }
                },
                SettingsUi.switchRow(this, getString(R.string.legacy_auto_connect), getString(R.string.legacy_auto_connect_caption), checked = config.autoConnect) {
                    save { it.copy(autoConnect = !it.autoConnect) }
                },
            )), GAP)
            body.stack(SettingsUi.group(this, getString(R.string.legacy_section_sound), soundRows(config)), GAP)
            body.stack(SettingsUi.group(this, getString(R.string.legacy_section_picture), pictureRows(config)), GAP)
            body.stack(SettingsUi.group(this, getString(R.string.legacy_section_split), splitRows(config)), GAP)
            body.stack(SettingsUi.group(this, getString(R.string.legacy_section_input), inputRows(config)), GAP)
            body.stack(SettingsUi.card(this, advancedRows(config)), GAP)
        }
        val header = AutoBridgeDesign.header(this, getString(R.string.legacy_title), onBack = { finish() })
        AutoBridgeDesign.showPage(this, AutoBridgeDesign.page(this, header = header, body = body))
    }

    /** What is happening now, and the one thing to do about it. */
    private fun hero(status: LinkStatus): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = AutoBridgeDesign.surface(context, AutoBridgeDesign.SURFACE, 20)
        val pad = dp(18)
        setPadding(pad, pad, pad, pad)
        val connected = status is LinkStatus.Connected || presentation != null
        addView(TextView(context).apply {
            text = getString(
                when {
                    connected -> R.string.legacy_hero_connected
                    status is LinkStatus.Detected -> R.string.legacy_hero_detected
                    status is LinkStatus.Unsupported -> R.string.legacy_hero_unsupported
                    status is LinkStatus.NoDisplay -> R.string.legacy_hero_waiting
                    else -> R.string.legacy_hero_off
                }
            )
            textSize = 20f
            typeface = AppFonts.bold()
            setTextColor(if (connected) AutoBridgeDesign.ACCENT_ONLINE else AutoBridgeDesign.TEXT)
        })
        addView(TextView(context).apply {
            text = heroText(status)
            textSize = 15f
            setLineSpacing(0f, 1.15f)
            setTextColor(AutoBridgeDesign.TEXT_MUTED)
            setPadding(0, dp(6), 0, 0)
        })
        fun button(label: Int, primary: Boolean, onClick: () -> Unit) = addView(
            AutoBridgeDesign.pill(context, getString(label), primary = primary, onClick = onClick).apply {
                (this as TextView).textSize = 16f
                minimumHeight = dp(52)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) }
        )
        when {
            connected -> button(R.string.legacy_disconnect, primary = false) {
                dismissPresentation()
                LegacyLink.disconnect()
                render()
            }
            status is LinkStatus.Detected -> button(R.string.legacy_connect, primary = true) { connect() }
            status is LinkStatus.Off -> button(R.string.legacy_enable, primary = true) { confirmEnable() }
            else -> button(R.string.legacy_cast, primary = false) { openSettings(Settings.ACTION_CAST_SETTINGS, Settings.ACTION_DISPLAY_SETTINGS) }
        }
    }

    private fun heroText(status: LinkStatus): String = when (status) {
        LinkStatus.Off -> getString(R.string.legacy_status_off)
        LinkStatus.NoDisplay -> getString(R.string.legacy_status_no_display)
        is LinkStatus.Unsupported -> getString(
            when (status.reason) {
                UnsupportedReason.PRIVATE_DISPLAY -> R.string.legacy_status_private
                UnsupportedReason.NOT_A_PRESENTATION_DISPLAY -> R.string.legacy_status_not_presentation
                UnsupportedReason.INVALID -> R.string.legacy_status_invalid
            }
        )
        is LinkStatus.Detected -> status.name
        is LinkStatus.Connected -> status.name
    }

    private fun soundRows(config: LegacyLinkConfig): List<View> {
        val audio = getSystemService(AudioManager::class.java)
        val rows = mutableListOf(SettingsUi.switchRow(
            this, getString(R.string.legacy_sound_display), getString(R.string.legacy_sound_display_caption), checked = config.soundOnDisplay,
        ) { save { it.copy(soundOnDisplay = !it.soundOnDisplay) } })
        rows += SettingsUi.choiceRow(
            this, getString(R.string.legacy_sound_system), LegacyAudio.systemOutput(audio)?.let(::outputName).orEmpty(),
            getString(R.string.legacy_sound_system_caption),
        ) { chooseOutput() }
        if (LegacyLink.isSamsung) {
            rows += SettingsUi.captionRow(this, getString(R.string.legacy_dex), getString(R.string.legacy_dex_caption))
        }
        return rows
    }

    private fun outputName(device: AudioDeviceInfo): String = when (AudioRoute.classify(device.type)) {
        AudioRouteKind.SPEAKER -> getString(R.string.legacy_sound_phone)
        // Only these carry a name a person gave them; the rest report the driver's.
        AudioRouteKind.BLUETOOTH, AudioRouteKind.USB ->
            device.productName?.toString()?.ifBlank { null } ?: getString(R.string.legacy_sound_other)
        else -> getString(
            if (AudioRoute.screenOutput(listOf(device.type)) != null) R.string.legacy_sound_screen else R.string.legacy_sound_other
        )
    }

    /** Android's own list of outputs, where there is one; the sound settings otherwise. */
    private fun chooseOutput() {
        val shown = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            runCatching { MediaRouter2.getInstance(this).showSystemOutputSwitcher() }.getOrDefault(false)
        if (!shown) openSettings(Settings.ACTION_SOUND_SETTINGS)
    }

    private fun pictureRows(config: LegacyLinkConfig): List<View> = listOfNotNull(
        segmentBlock(
            R.string.legacy_scaling,
            listOf(
                LegacyScaling.FIT to getString(R.string.legacy_scaling_fit),
                LegacyScaling.FILL to getString(R.string.legacy_scaling_fill),
                LegacyScaling.STRETCH to getString(R.string.legacy_scaling_stretch),
            ),
            config.scaling,
        ) { scaling -> save { it.copy(scaling = scaling) } },
        SettingsUi.sliderRow(
            this, getString(R.string.legacy_overscan), LegacyViewport.MAX_OVERSCAN_PERCENT, config.overscanPercent, { "$it%" },
        ) { percent -> save { it.copy(overscanPercent = percent) } },
        SettingsUi.valueRow(this, getString(R.string.legacy_density), densityName(config.densityDpi)) {
            pick(R.string.legacy_density, DENSITIES, config.densityDpi, ::densityName) { dpi -> save { it.copy(densityDpi = dpi) } }
        },
        SettingsUi.valueRow(this, getString(R.string.legacy_resolution), sizeName(config.requestedSize)) { pickSize(config) },
        SettingsUi.valueRow(this, getString(R.string.legacy_picture_reset), "") {
            // The profile goes too: a stored one may carry a size of its own.
            save {
                it.copy(
                    scaling = LegacyScaling.FIT, overscanPercent = 0, densityDpi = 0,
                    resolution = null, profile = LegacyDisplayProfile.GENERIC_HDMI,
                )
            }
        }.takeIf { config.scaling != LegacyScaling.FIT || config.overscanPercent != 0 || config.densityDpi != 0 || config.requestedSize != null },
    )

    private fun splitRows(config: LegacyLinkConfig): List<View> {
        val panes = config.panes
        val share = panes.mainPercent.takeIf { it in LegacyPaneLayout.SHARES } ?: 50
        val rows = mutableListOf(segmentBlock(
            R.string.legacy_panes,
            listOf(
                LegacyPaneLayout.FULL to getString(R.string.legacy_panes_full),
                LegacyPaneLayout.of(stacked = false, share) to getString(R.string.legacy_panes_side),
                LegacyPaneLayout.of(stacked = true, share) to getString(R.string.legacy_panes_stacked),
            ),
            panes,
        ) { picked -> save { it.copy(panes = picked) } })
        if (panes != LegacyPaneLayout.FULL) {
            rows += segmentBlock(
                R.string.legacy_panes_share, LegacyPaneLayout.SHARES.map { it to "$it%" }, panes.mainPercent,
            ) { percent -> save { it.copy(panes = LegacyPaneLayout.of(panes.stacked, percent)) } }
            rows += segmentBlock(
                R.string.legacy_panel,
                listOf(
                    LegacyPanel.MEDIA to getString(R.string.legacy_panel_media),
                    LegacyPanel.WEB to getString(R.string.legacy_panel_web),
                ),
                config.panel,
            ) { panel -> save { it.copy(panel = panel) } }
            if (config.panel == LegacyPanel.WEB) {
                rows += SettingsUi.valueRow(this, getString(R.string.legacy_panel_url), config.panelUrl) {
                    ask(R.string.legacy_panel_url, config.panelUrl, InputType.TYPE_TEXT_VARIATION_URI) { url ->
                        if (url.startsWith("https://")) save { it.copy(panelUrl = url) }
                        else Toast.makeText(this, R.string.legacy_panel_url_invalid, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        return rows
    }

    /** Without anything to touch with, only how to get it; the tools appear with the device. */
    private fun inputRows(config: LegacyLinkConfig): List<View> {
        val devices = LegacyInput.devices()
        val rows = mutableListOf<View>()
        if (devices.isEmpty() && !SimulatorTransport.isClientConnected) {
            rows += SettingsUi.captionRow(this, getString(R.string.legacy_input_none), getString(R.string.legacy_input_none_caption))
            rows += SettingsUi.valueRow(this, getString(R.string.legacy_open_bluetooth), "") { openSettings(Settings.ACTION_BLUETOOTH_SETTINGS) }
        } else {
            devices.forEach { rows += SettingsUi.captionRow(this, it.name, deviceKinds(it)) }
            rows += SettingsUi.choiceRow(this, getString(R.string.legacy_input_bridge), "", getString(R.string.legacy_input_bridge_caption)) {
                startActivity(LegacyInputActivity.intent(this))
            }
            rows += SettingsUi.choiceRow(this, getString(R.string.legacy_calibrate), "", getString(R.string.legacy_calibrate_caption)) {
                startActivity(LegacyInputActivity.intent(this, calibrate = true))
            }
        }
        if (config.calibration != TouchCalibration.IDENTITY) {
            rows += SettingsUi.valueRow(this, getString(R.string.legacy_calibrate_reset), "") {
                save { it.copy(calibration = TouchCalibration.IDENTITY) }
            }
        }
        return rows
    }

    private fun advancedRows(config: LegacyLinkConfig): List<View> {
        val rows = mutableListOf(SettingsUi.valueRow(
            this, getString(R.string.legacy_advanced), getString(if (advanced) R.string.legacy_advanced_hide else R.string.legacy_advanced_show),
        ) {
            advanced = !advanced
            render()
        })
        if (!advanced) return rows
        val names = LegacyLink.displays(this).filter(LegacyLinkRules::isCandidate).map { it.name }
        val options = (listOf(null) + names + config.preferredDisplay).distinct()
        val name = { display: String? -> display ?: getString(R.string.legacy_automatic) }
        rows += SettingsUi.valueRow(this, getString(R.string.legacy_display_selection), name(config.preferredDisplay)) {
            pick(R.string.legacy_display_selection, options, config.preferredDisplay, name) { picked -> save { it.copy(preferredDisplay = picked) } }
        }
        val duo = LegacyLinkExtensions.duoScreenIntent(this)
        if (duo != null && LegacyLink.status.value is LinkStatus.Connected) {
            rows += SettingsUi.choiceRow(this, getString(R.string.legacy_duo), "", getString(R.string.legacy_duo_caption)) {
                LegacyLink.topWindow?.startActivity(duo)
            }
        }
        rows += SettingsUi.captionRow(this, getString(R.string.legacy_section_diagnostics), diagnostics())
        return rows
    }

    private fun confirmEnable() {
        AlertDialog.Builder(this)
            .setTitle(R.string.legacy_title)
            .setMessage(R.string.legacy_safety_notice)
            .setPositiveButton(R.string.legacy_enable) { _, _ ->
                save {
                    it.copy(
                        enabled = true,
                        mode = if (it.mode == ConnectionMode.ANDROID_AUTO) ConnectionMode.LEGACY_HDMI else it.mode,
                    )
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun diagnostics(): String = buildString {
        val manager = getSystemService(android.hardware.display.DisplayManager::class.java)
        manager?.displays.orEmpty().filter { it.displayId != 0 }.forEach { display ->
            val mode = display.mode
            appendLine("${display.name} (#${display.displayId}) ${mode.physicalWidth}x${mode.physicalHeight} @ ${"%.0f".format(mode.refreshRate)} Hz")
        }
        val touch = LegacyInput.devices().any { it.touch || it.pointer }
        appendLine(getString(if (touch) R.string.legacy_touch_available else R.string.legacy_touch_none))
        if (SimulatorTransport.isClientConnected) appendLine(getString(R.string.legacy_simulator_connected))
        val audio = getSystemService(AudioManager::class.java)?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
        val external = audio.filter { it.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE && it.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER && it.type != AudioDeviceInfo.TYPE_TELEPHONY }
        appendLine(getString(R.string.legacy_audio_outputs, external.joinToString { it.productName.toString() }.ifEmpty { "-" }))
        val s = LegacyStats.snapshot()
        append("frames=${s.frames} fps=${"%.1f".format(s.framesPerSecond)} draw=${"%.1f".format(s.lastDrawMs)}ms max=${"%.1f".format(s.maxDrawMs)}ms ")
        append("cpu=${"%.0f".format(s.cpuPercent)}% pss=${s.memoryMb}MB input=${LegacyInput.delivered}")
    }

    private fun deviceKinds(device: LegacyInputDevice): String = listOfNotNull(
        getString(R.string.legacy_device_touch).takeIf { device.touch },
        getString(R.string.legacy_device_pointer).takeIf { device.pointer },
        getString(R.string.legacy_device_keys).takeIf { device.keys },
    ).joinToString()

    private fun sizeName(size: LegacySize?) = size?.toString() ?: getString(R.string.legacy_automatic)

    private fun densityName(dpi: Int) = getString(
        when {
            dpi == 0 -> R.string.legacy_automatic
            dpi <= 140 -> R.string.legacy_density_smallest
            dpi <= 160 -> R.string.legacy_density_small
            dpi <= 200 -> R.string.legacy_density_medium
            dpi <= 240 -> R.string.legacy_density_large
            else -> R.string.legacy_density_largest
        }
    )

    private fun pickSize(config: LegacyLinkConfig) {
        val current = config.requestedSize
        val sizes = (listOf(null) + LegacySize.PRESETS + current).distinct()
        val labels = sizes.map(::sizeName) + getString(R.string.legacy_resolution_custom)
        fun use(size: LegacySize?) = save { it.copy(resolution = size, profile = LegacyDisplayProfile.GENERIC_HDMI) }
        AlertDialog.Builder(this).setTitle(R.string.legacy_resolution)
            .setSingleChoiceItems(labels.toTypedArray(), sizes.indexOf(current)) { dialog, index ->
                dialog.dismiss()
                if (index < sizes.size) use(sizes[index])
                else ask(R.string.legacy_resolution_custom, current?.toString() ?: "800x480", InputType.TYPE_CLASS_TEXT) { text ->
                    val size = LegacySize.parse(text)
                    if (size == null) Toast.makeText(this, R.string.legacy_resolution_invalid, Toast.LENGTH_LONG).show()
                    else use(size)
                }
            }.show()
    }

    private fun openSettings(vararg actions: String) {
        if (actions.none { runCatching { startActivity(Intent(it)) }.isSuccess }) {
            Toast.makeText(this, R.string.legacy_settings_missing, Toast.LENGTH_LONG).show()
        }
    }

    private fun ask(title: Int, seed: String, inputType: Int, onText: (String) -> Unit) {
        val field = EditText(this).apply {
            this.inputType = InputType.TYPE_CLASS_TEXT or inputType
            setText(seed)
        }
        AlertDialog.Builder(this).setTitle(title).setView(field)
            .setPositiveButton(android.R.string.ok) { _, _ -> onText(field.text.toString().trim()) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun <T> pick(title: Int, options: List<T>, current: T, name: (T) -> String, onPick: (T) -> Unit) {
        AlertDialog.Builder(this).setTitle(title)
            .setSingleChoiceItems(options.map(name).toTypedArray(), options.indexOf(current)) { dialog, index ->
                dialog.dismiss()
                onPick(options[index])
            }.show()
    }

    /** The options under their title: beside it, Thai labels would not fit. */
    private fun <T> segmentBlock(title: Int, options: List<Pair<T, String>>, selected: T, onPick: (T) -> Unit): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            addView(TextView(context).apply {
                text = getString(title)
                textSize = 16f
                typeface = AppFonts.medium()
                setTextColor(AutoBridgeDesign.TEXT)
            })
            val control = SettingsUi.segments(context, options, selected, onPick) as LinearLayout
            for (i in 0 until control.childCount) {
                control.getChildAt(i).layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
            }
            addView(control, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
