package dev.autobridge.projection

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.browser.BrowserActivity
import dev.autobridge.projection.desktop.DesktopCarEntry
import dev.autobridge.i18n.AppLocale
import dev.autobridge.input.ShizukuInputBackend
import dev.autobridge.settings.ScreenAppearance
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.stack
import dev.autobridge.ui.SettingsUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import dev.autobridge.ui.AppFonts

/**
 * Walks the user through making the projection browser visible on Android Auto. Projection-flavor
 * only (personal/lab); never compiled into the store build.
 *
 * The hard requirement is the installer-source rewrite ([InstallerSpoofController]); the "Unknown
 * sources" toggle in Android Auto's own developer settings is a separate, manual step the app
 * cannot flip, so it is explained rather than automated.
 */
class ProjectionSetupActivity : Activity() {
    companion object {
        private const val REQUEST_NOTIFICATIONS = 4101

        fun intent(context: Context): Intent = Intent(context, ProjectionSetupActivity::class.java)
    }

    private val scope = CoroutineScope(Dispatchers.Main)

    /** True while the installer rewrite runs, so the button reads "Working…" and ignores taps. */
    private var working = false

    private val onAdbChange: () -> Unit = { if (!isFinishing && !isDestroyed) render() }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, _ -> render() }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.autobridge.ui.AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // System and Auto modes depend on night mode and the clock, which may have moved on.
        dev.autobridge.settings.AppearanceStore.refreshPalette(this)
        dev.autobridge.settings.ScreenAppearance.applyWindow(this)
        runCatching { Shizuku.addRequestPermissionResultListener(permissionListener) }
        AdbSelfInstall.onChange = onAdbChange
        render()
    }

    override fun onResume() {
        super.onResume()
        AdbSelfInstall.resume(this)
        render()
    }

    override fun onDestroy() {
        // A recreated page (rotation) has already put its own listener here by now.
        if (AdbSelfInstall.onChange === onAdbChange) AdbSelfInstall.onChange = null
        runCatching { Shizuku.removeRequestPermissionResultListener(permissionListener) }
        super.onDestroy()
    }

    /**
     * The page in the app's settings style: a status card, the one action as a full-width button,
     * the Bridge Mirror switch, and the manual Android Auto steps as a numbered card. Rebuilt on
     * every change, like the other settings pages, so it never shows a stale state.
     */
    private fun render() {
        val visible = InstallerSpoofController.isAlreadyVisible(this)
        val installer = InstallerSpoofController.currentInstaller(this) ?: getString(R.string.projection_setup_installer_none)
        val shizukuRunning = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val shizuku = getString(
            when {
                !shizukuRunning -> R.string.projection_setup_shizuku_not_running
                ShizukuInputBackend.isPermissionGranted -> R.string.projection_setup_shizuku_ready
                else -> R.string.projection_setup_shizuku_needs_permission
            }
        )
        val body = AutoBridgeDesign.body(this)

        body.stack(SettingsUi.group(this, getString(R.string.projection_setup_status_section), listOf(
            SettingsUi.valueRow(
                this, getString(R.string.projection_setup_status_label),
                getString(if (visible) R.string.projection_setup_status_visible else R.string.projection_setup_status_hidden)
            ) {},
            SettingsUi.valueRow(this, getString(R.string.projection_setup_installer_label), installer) {},
            SettingsUi.valueRow(this, "Shizuku", shizuku) {},
        )), gap = 14)

        if (!visible) {
            val busy = working || AdbSelfInstall.state == AdbSelfInstall.State.WORKING
            body.stack(
                ScreenAppearance.primaryButton(
                    this, getString(if (busy) R.string.projection_setup_working else R.string.projection_setup_enable),
                    if (busy) ScreenAppearance.ButtonState.LOADING else ScreenAppearance.ButtonState.ENABLED
                ) { onAction() },
                gap = 14
            )
            body.stack(TextView(this).apply {
                text = adbStatus()
                textSize = 14f
                setTextColor(AutoBridgeDesign.TEXT)
                setPadding(dp(4), 0, dp(4), 0)
            })
            // Shizuku is optional now, but someone who already runs it can use it with one tap.
            if (shizukuRunning && !ShizukuInputBackend.isPermissionGranted) {
                body.stack(AutoBridgeDesign.pill(this, getString(R.string.projection_setup_grant_shizuku)) {
                    ShizukuInputBackend.requestPermission()
                })
            }
        }

        // Bridge Web is unlisted by default (AutoBridge is the one Android Auto entry); this lists it
        // again for the one thing only it can do, the split screen beside Maps.
        val webShown = isListed(webService)
        body.stack(SettingsUi.group(this, "Bridge Web", listOf(
            SettingsUi.switchRow(
                this,
                title = getString(R.string.projection_setup_web_title),
                caption = getString(R.string.projection_setup_web_caption),
                icon = R.drawable.ic_browser_split,
                accent = AutoBridgeDesign.ACCENT,
                checked = webShown,
            ) { setListed(webService, !webShown); render() },
        )), gap = 14)

        // AutoBridge Browser is listed by default (its own car launcher entry, with the phone's
        // keyboard); this hides it for a driver who only wants AutoBridge on the car.
        val browserShown = isBrowserEntryShown()
        body.stack(SettingsUi.group(this, getString(R.string.car_browser_entry_label), listOf(
            SettingsUi.switchRow(
                this,
                title = getString(R.string.projection_setup_browser_title),
                caption = getString(R.string.projection_setup_browser_caption),
                icon = R.drawable.ic_tile_web,
                accent = AutoBridgeDesign.ACCENT,
                checked = browserShown,
            ) { setBrowserEntryShown(!browserShown); render() },
        )), gap = 14)

        // AutoBridge Chrome (the desktop browser as its own car entry, with the phone's keyboard) is
        // off by default; this lists it.
        val desktopShown = isListed(desktopEntry)
        body.stack(SettingsUi.group(this, getString(R.string.desktop_car_entry_label), listOf(
            SettingsUi.switchRow(
                this,
                title = getString(R.string.projection_setup_desktop_title),
                caption = getString(R.string.projection_setup_desktop_caption),
                icon = R.drawable.ic_browser_desktop,
                accent = AutoBridgeDesign.ACCENT,
                checked = desktopShown,
            ) { setListed(desktopEntry, !desktopShown); render() },
        )), gap = 14)
        val duoShown = isListed(duoTouchService)
        body.stack(SettingsUi.group(this, getString(R.string.duo_window_entry_label), listOf(
            SettingsUi.switchRow(
                this,
                title = getString(R.string.projection_setup_duo_title),
                caption = getString(R.string.projection_setup_duo_caption),
                icon = R.drawable.ic_browser_split,
                accent = AutoBridgeDesign.ACCENT,
                checked = duoShown,
            ) { setListed(duoTouchService, !duoShown); render() },
        )), gap = 14)
        val mirrorShown = isMirrorShown()
        body.stack(SettingsUi.group(this, "Bridge Mirror", listOf(
            SettingsUi.switchRow(
                this,
                title = getString(R.string.projection_setup_mirror_title),
                caption = getString(R.string.projection_setup_mirror_caption),
                icon = R.drawable.ic_tile_mirror,
                accent = AutoBridgeDesign.ACCENT,
                checked = mirrorShown,
            ) { setMirrorShown(!mirrorShown); render() },
        )), gap = 14)

        body.stack(SettingsUi.group(this, getString(R.string.projection_setup_steps_section), listOf(
            stepRow(1, getString(R.string.projection_setup_step_1)),
            stepRow(2, getString(R.string.projection_setup_step_2)),
            stepRow(3, getString(R.string.projection_setup_step_3)),
        )), gap = 14)

        body.stack(TextView(this).apply {
            text = getString(R.string.projection_setup_why)
            textSize = 13f
            setTextColor(AutoBridgeDesign.TEXT_MUTED)
            setPadding(dp(4), 0, dp(4), 0)
        })

        AutoBridgeDesign.showPage(
            this,
            AutoBridgeDesign.page(
                context = this,
                header = AutoBridgeDesign.header(
                    context = this,
                    title = getString(R.string.settings_projection_setup),
                    subtitle = getString(R.string.settings_projection_setup_caption),
                    onBack = { finish() }
                ),
                body = body
            )
        )
    }

    /** A numbered step: an accent-tinted number badge beside the instruction. */
    private fun stepRow(number: Int, text: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        addView(TextView(this@ProjectionSetupActivity).apply {
            this.text = number.toString()
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(AutoBridgeDesign.ACCENT)
            typeface = AppFonts.bold()
            background = AutoBridgeDesign.surface(
                this@ProjectionSetupActivity, AutoBridgeDesign.tint(AutoBridgeDesign.ACCENT, 0.16f), 12,
                AutoBridgeDesign.tint(AutoBridgeDesign.ACCENT, 0.3f)
            )
        }, LinearLayout.LayoutParams(dp(36), dp(36)))
        addView(TextView(this@ProjectionSetupActivity).apply {
            this.text = text
            textSize = 14.5f
            setTextColor(AutoBridgeDesign.TEXT)
            setPadding(dp(12), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun onAction() {
        if (working) return
        // Root or a granted Shizuku does it in one go. Otherwise the phone's own Wireless debugging,
        // which needs no other app; only Android 10, which has none, still needs Shizuku.
        if (!InstallerSpoofController.canAttempt()) {
            when {
                !AdbSelfInstall.isSupported -> toast(getString(R.string.projection_setup_start_shizuku))
                // The pairing code is typed into a notification.
                android.os.Build.VERSION.SDK_INT >= 33 && !notificationsAllowed() ->
                    requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
                else -> AdbSelfInstall.start(this)
            }
            return
        }
        working = true
        render()
        scope.launch {
            val result = withContext(Dispatchers.IO) { InstallerSpoofController.makeVisible(this@ProjectionSetupActivity) }
            working = false
            when (result) {
                is InstallerSpoofController.Result.AlreadyTrusted -> toast(getString(R.string.projection_setup_already_visible))
                is InstallerSpoofController.Result.Success ->
                    toast(getString(R.string.projection_setup_done, result.method.toString()))
                is InstallerSpoofController.Result.NoPrivilege -> toast(getString(R.string.projection_setup_no_privilege))
                is InstallerSpoofController.Result.Failed -> toast(getString(R.string.projection_setup_failed, result.detail))
            }
            if (!isFinishing && !isDestroyed) render()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_NOTIFICATIONS) return
        if (notificationsAllowed()) AdbSelfInstall.start(this)
        else toast(getString(R.string.projection_setup_adb_notifications))
    }

    private fun notificationsAllowed(): Boolean =
        getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()

    /** What the button does, or what it is waiting for. */
    private fun adbStatus(): String = when (AdbSelfInstall.state) {
        AdbSelfInstall.State.IDLE -> getString(R.string.projection_setup_adb_intro)
        AdbSelfInstall.State.DEVELOPER_OPTIONS_OFF -> getString(R.string.projection_setup_adb_developer_off)
        AdbSelfInstall.State.WIRELESS_DEBUGGING_OFF -> getString(R.string.projection_setup_adb_wireless_off)
        AdbSelfInstall.State.UNREACHABLE -> getString(dev.autobridge.duoscreen.R.string.duo_screen_adb_unreachable)
        AdbSelfInstall.State.PAIRING -> getString(R.string.projection_setup_adb_pairing)
        AdbSelfInstall.State.WORKING -> getString(R.string.projection_setup_adb_working)
        AdbSelfInstall.State.BLOCKED_BY_USB_INSTALL -> getString(R.string.projection_setup_adb_usb_blocked)
        AdbSelfInstall.State.FAILED -> getString(R.string.projection_setup_failed, AdbSelfInstall.error)
    }

    private val mirrorService get() = ComponentName(this, ProjectionMirrorCarService::class.java)
    private val webService get() = ComponentName(this, ProjectionCarService::class.java)

    private val desktopEntry get() = ComponentName(this, DesktopCarEntry.NAME)
    private val duoTouchService get() = ComponentName(this, DuoScreenCarService::class.java)
    private val browserEntry get() = ComponentName(this, BrowserActivity.CAR_ENTRY)

    /** On unless switched off: unlike the projection services, the manifest declares it enabled. */
    private fun isBrowserEntryShown(): Boolean =
        packageManager.getComponentEnabledSetting(browserEntry) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED

    private fun setBrowserEntryShown(shown: Boolean) {
        if (shown == isBrowserEntryShown()) return
        packageManager.setComponentEnabledSetting(
            browserEntry,
            if (shown) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP
        )
        toast(getString(R.string.projection_setup_reconnect))
    }

    /** Off unless switched on: the manifest declares the service disabled; see the comment there. */
    private fun isMirrorShown(): Boolean = isListed(mirrorService)

    /** Both projection services are declared disabled, so only an explicit "enabled" lists one. */
    private fun isListed(service: ComponentName): Boolean =
        packageManager.getComponentEnabledSetting(service) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    /**
     * Lists or unlists a projection service on Android Auto. Off goes back to the manifest's
     * default (disabled) rather than to an explicit "disabled", so a later build that changes the
     * default is not overridden by an old choice.
     */
    private fun setListed(service: ComponentName, listed: Boolean) {
        if (listed == isListed(service)) return
        packageManager.setComponentEnabledSetting(
            service,
            if (listed) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            PackageManager.DONT_KILL_APP
        )
        toast(getString(R.string.projection_setup_reconnect))
    }

    /**
     * Lists or unlists Bridge Mirror on Android Auto by enabling or disabling its service. It is
     * the second projection service this app declares, added after the last version on which the
     * host offered its split screen beside Maps for Bridge Web, so this lets that be tested on the
     * car without a separate build.
     */
    private fun setMirrorShown(shown: Boolean) = setListed(mirrorService, shown)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
}
