package dev.autobridge.legacylink

import android.app.Activity
import android.app.AlertDialog
import android.app.Presentation
import android.content.Context
import android.content.Intent
import android.hardware.input.InputManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.i18n.AppLocale
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.stack
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Settings > Car & Connection > LegacyLink. Every status line is read from Android when drawn. */
class LegacyLinkSettingsActivity : Activity() {

    companion object {
        private const val EXTRA_CONNECT = "connect"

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

    private val inputListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = render()
        override fun onInputDeviceRemoved(deviceId: Int) = render()
        override fun onInputDeviceChanged(deviceId: Int) = render()
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.rebase(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        releaseBack = dev.autobridge.ui.SystemBack.register(this) { finish() }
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
        val status = LegacyLink.status.value
        val body = AutoBridgeDesign.body(this)

        body.stack(
            row(R.string.legacy_enable, getString(R.string.legacy_enable_caption), checked = config.enabled) {
                if (config.enabled) save { it.copy(enabled = false) } else confirmEnable()
            }
        )
        if (!config.enabled) return show(body)

        section(body, R.string.legacy_section_connection)
        body.stack(choice(R.string.legacy_mode, config.mode, ConnectionMode.entries, ::modeName) { mode ->
            save { it.copy(mode = mode) }
        })
        if (!config.mode.usesExternalDisplay) {
            body.stack(note(getString(R.string.legacy_android_auto_note)))
            return show(body)
        }
        body.stack(note(statusText(status)))
        if (status is LinkStatus.Detected && presentation == null) {
            body.stack(AutoBridgeDesign.pill(this, getString(R.string.legacy_connect), primary = true) { connect() })
        }
        if (status is LinkStatus.Connected || presentation != null) {
            body.stack(AutoBridgeDesign.pill(this, getString(R.string.legacy_disconnect)) {
                dismissPresentation()
                LegacyLink.disconnect()
                render()
            })
        }
        body.stack(row(R.string.legacy_auto_connect, getString(R.string.legacy_auto_connect_caption), checked = config.autoConnect) {
            save { it.copy(autoConnect = !it.autoConnect) }
        })

        section(body, R.string.legacy_section_display)
        val displays = LegacyLink.displays(this).filter(LegacyLinkRules::isCandidate)
        body.stack(choice(
            R.string.legacy_display_selection, config.preferredDisplay, listOf<String?>(null) + displays.map { it.name },
            { it ?: getString(R.string.legacy_automatic) },
        ) { name -> save { it.copy(preferredDisplay = name) } })
        body.stack(choice(R.string.legacy_profile, config.profile, LegacyDisplayProfile.entries, ::profileName) { profile ->
            save { it.copy(profile = profile) }
        })
        body.stack(resolutionRow(config))
        body.stack(choice(R.string.legacy_scaling, config.scaling, LegacyScaling.entries, ::scalingName) { scaling ->
            save { it.copy(scaling = scaling) }
        })
        body.stack(choice(
            R.string.legacy_density, config.densityDpi, listOf(0, 140, 160, 200, 240, 320),
            { if (it == 0) getString(R.string.legacy_automatic) else "$it dpi" },
        ) { dpi -> save { it.copy(densityDpi = dpi) } })
        body.stack(choice(R.string.legacy_overscan, config.overscanPercent, listOf(0, 2, 3, 5, 7, 10), { "$it%" }) { percent ->
            save { it.copy(overscanPercent = percent) }
        })

        section(body, R.string.legacy_section_input)
        val devices = LegacyInput.devices()
        body.stack(note(
            if (devices.isEmpty()) getString(R.string.legacy_input_none)
            else devices.joinToString("\n") { "${it.name}: ${deviceKinds(it)}" }
        ))
        body.stack(row(R.string.legacy_input_bridge, getString(R.string.legacy_input_bridge_caption)) {
            startActivity(LegacyInputActivity.intent(this))
        })
        body.stack(row(R.string.legacy_calibrate, getString(R.string.legacy_calibrate_caption)) {
            startActivity(LegacyInputActivity.intent(this, calibrate = true))
        })
        if (config.calibration != TouchCalibration.IDENTITY) {
            body.stack(AutoBridgeDesign.pill(this, getString(R.string.legacy_calibrate_reset)) {
                save { it.copy(calibration = TouchCalibration.IDENTITY) }
            })
        }

        section(body, R.string.legacy_section_split)
        body.stack(choice(R.string.legacy_panes, config.panes, LegacyPaneLayout.entries, ::paneName) { panes ->
            save { it.copy(panes = panes) }
        })
        body.stack(choice(R.string.legacy_panel, config.panel, LegacyPanel.entries, ::panelName) { panel ->
            save { it.copy(panel = panel) }
        })
        if (config.panel == LegacyPanel.WEB) {
            body.stack(row(R.string.legacy_panel_url, config.panelUrl) {
                ask(R.string.legacy_panel_url, config.panelUrl, InputType.TYPE_TEXT_VARIATION_URI) { url ->
                    if (url.startsWith("https://")) save { it.copy(panelUrl = url) }
                }
            })
        }
        val duo = LegacyLinkExtensions.duoScreenIntent(this)
        if (duo != null && status is LinkStatus.Connected) {
            body.stack(row(R.string.legacy_duo, getString(R.string.legacy_duo_caption)) {
                LegacyLink.topWindow?.startActivity(duo)
            })
        }

        section(body, R.string.legacy_section_diagnostics)
        body.stack(note(diagnostics(config)))
        show(body)
    }

    private fun show(body: LinearLayout) {
        val header = AutoBridgeDesign.header(this, getString(R.string.legacy_title), onBack = { finish() })
        AutoBridgeDesign.showPage(this, AutoBridgeDesign.page(this, header = header, body = body))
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

    private fun statusText(status: LinkStatus): String = when (status) {
        LinkStatus.Off -> getString(R.string.legacy_status_off)
        LinkStatus.NoDisplay -> getString(R.string.legacy_status_no_display)
        is LinkStatus.Unsupported -> getString(
            when (status.reason) {
                UnsupportedReason.PRIVATE_DISPLAY -> R.string.legacy_status_private
                UnsupportedReason.NOT_A_PRESENTATION_DISPLAY -> R.string.legacy_status_not_presentation
                UnsupportedReason.INVALID -> R.string.legacy_status_invalid
            }
        )
        is LinkStatus.Detected -> getString(R.string.legacy_status_detected, status.name)
        is LinkStatus.Connected -> getString(R.string.legacy_status_connected, status.name)
    }

    private fun diagnostics(config: LegacyLinkConfig): String = buildString {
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
        append("cpu=${"%.0f".format(s.cpuPercent)}% pss=${s.memoryMb}MB input=${LegacyInput.delivered} mode=${config.mode}")
    }

    private fun deviceKinds(device: LegacyInputDevice): String = listOfNotNull(
        getString(R.string.legacy_device_touch).takeIf { device.touch },
        getString(R.string.legacy_device_pointer).takeIf { device.pointer },
        getString(R.string.legacy_device_keys).takeIf { device.keys },
    ).joinToString()

    private fun modeName(mode: ConnectionMode) = getString(
        when (mode) {
            ConnectionMode.ANDROID_AUTO -> R.string.legacy_mode_android_auto
            ConnectionMode.LEGACY_HDMI -> R.string.legacy_mode_hdmi
            ConnectionMode.LEGACY_HDMI_HID -> R.string.legacy_mode_hdmi_hid
            ConnectionMode.LEGACY_SIMULATOR -> R.string.legacy_mode_simulator
            ConnectionMode.WIRELESS_DISPLAY -> R.string.legacy_mode_wireless
        }
    )

    private fun profileName(profile: LegacyDisplayProfile) = getString(
        when (profile) {
            LegacyDisplayProfile.GENERIC_HDMI -> R.string.legacy_profile_hdmi
            LegacyDisplayProfile.GENERIC_HDMI_HID -> R.string.legacy_profile_hdmi_hid
            LegacyDisplayProfile.HONDA_LEGACY -> R.string.legacy_profile_honda
            LegacyDisplayProfile.WIRELESS_DISPLAY -> R.string.legacy_profile_wireless
            LegacyDisplayProfile.SIMULATOR -> R.string.legacy_profile_simulator
        }
    )

    private fun scalingName(scaling: LegacyScaling) = getString(
        when (scaling) {
            LegacyScaling.FIT -> R.string.legacy_scaling_fit
            LegacyScaling.FILL -> R.string.legacy_scaling_fill
            LegacyScaling.STRETCH -> R.string.legacy_scaling_stretch
        }
    )

    private fun paneName(panes: LegacyPaneLayout): String = when (panes) {
        LegacyPaneLayout.FULL -> getString(R.string.legacy_panes_full)
        else -> getString(
            if (panes.stacked) R.string.legacy_panes_stacked else R.string.legacy_panes_side,
            panes.mainPercent, 100 - panes.mainPercent,
        )
    }

    private fun panelName(panel: LegacyPanel) =
        getString(if (panel == LegacyPanel.WEB) R.string.legacy_panel_web else R.string.legacy_panel_media)

    private fun resolutionRow(config: LegacyLinkConfig) = row(
        R.string.legacy_resolution,
        config.resolution?.toString()
            ?: config.requestedSize?.let { getString(R.string.legacy_resolution_profile, it.toString()) }
            ?: getString(R.string.legacy_automatic),
    ) {
        val labels = listOf(getString(R.string.legacy_automatic)) + LegacySize.PRESETS.map { it.toString() } +
            getString(R.string.legacy_resolution_custom)
        AlertDialog.Builder(this).setTitle(R.string.legacy_resolution)
            .setItems(labels.toTypedArray()) { _, index ->
                when (index) {
                    0 -> save { it.copy(resolution = null) }
                    labels.lastIndex -> ask(R.string.legacy_resolution_custom, "800x480", InputType.TYPE_CLASS_TEXT) { text ->
                        val size = LegacySize.parse(text)
                        if (size == null) Toast.makeText(this, R.string.legacy_resolution_invalid, Toast.LENGTH_LONG).show()
                        else save { it.copy(resolution = size) }
                    }
                    else -> save { it.copy(resolution = LegacySize.PRESETS[index - 1]) }
                }
            }.show()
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

    private fun <T> choice(title: Int, current: T, options: List<T>, name: (T) -> String, onPick: (T) -> Unit) =
        row(title, name(current)) {
            AlertDialog.Builder(this).setTitle(title)
                .setSingleChoiceItems(options.map(name).toTypedArray(), options.indexOf(current)) { dialog, index ->
                    dialog.dismiss()
                    onPick(options[index])
                }.show()
        }

    private fun row(title: Int, subtitle: String, checked: Boolean? = null, onClick: () -> Unit) =
        AutoBridgeDesign.contentRow(
            context = this, title = getString(title), subtitle = subtitle,
            accent = AutoBridgeDesign.ACCENT, checked = checked, onClick = onClick,
        )

    private fun section(body: LinearLayout, title: Int) =
        body.addView(AutoBridgeDesign.sectionLabel(this, getString(title)))

    private fun note(text: String) = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(AutoBridgeDesign.TEXT_MUTED)
    }
}
