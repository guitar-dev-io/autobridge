package dev.autobridge.projection

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import dev.autobridge.duoscreen.system.DuoScreenAdbOps
import dev.autobridge.duoscreen.system.DuoScreenAdbPairing
import dev.autobridge.install.InstallerSource
import dev.autobridge.install.ReturnToSetup
import dev.autobridge.logging.StructuredLog
import kotlin.concurrent.thread

/**
 * The "show on Android Auto" step with nothing but this phone: no computer, Shizuku, KingInstaller
 * or root. AutoBridge connects to the phone's own Wireless debugging (the ADB client Duo Screen
 * already has) and reinstalls itself in place with the Play Store as its recorded installer.
 *
 * A shell that AutoBridge starts itself would not do: it runs as AutoBridge's own user, and the
 * package manager ignores the installer an ordinary app names. ADB's shell user is allowed to.
 *
 * Success is never reported from here. The reinstall ends this process; the shell then opens
 * AutoBridge again, and [ReturnToSetup] brings the user back to the setup page.
 */
object AdbSelfInstall {
    private const val TAG = "PROJECTION"
    private const val INSTALL_TIMEOUT_MS = 120_000L

    enum class State {
        IDLE,
        /** Developer options are off, so Wireless debugging cannot be turned on yet. */
        DEVELOPER_OPTIONS_OFF,
        /** Waiting for the user to turn Wireless debugging on (or join a Wi-Fi). */
        WIRELESS_DEBUGGING_OFF,
        /** Wireless debugging is on, but this network does not let the phone reach it. */
        UNREACHABLE,
        /** Waiting for the pairing code in the notification. */
        PAIRING,
        WORKING,
        BLOCKED_BY_USB_INSTALL,
        FAILED,
    }

    @Volatile
    var state = State.IDLE
        private set

    @Volatile
    var error = ""
        private set

    /** Called on the main thread after [state] changes; the setup page sets it while it is open. */
    var onChange: (() -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())

    /** Wireless debugging came with Android 11. */
    val isSupported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /** Starts, or carries on from wherever the last attempt stopped. */
    fun start(context: Context) {
        if (state == State.WORKING) return
        val app = context.applicationContext
        if (globalSetting(app, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED) == 0) {
            set(State.DEVELOPER_OPTIONS_OFF)
            open(context, Settings.ACTION_DEVICE_INFO_SETTINGS)
            return
        }
        if (isWirelessDebuggingOn(app) == false) {
            waitForWirelessDebugging(context)
            return
        }
        set(State.WORKING)
        thread(name = "AdbSelfInstall", isDaemon = true) { install(app) }
    }

    /** Carries on by itself when the user comes back having turned Wireless debugging on. */
    fun resume(context: Context) {
        if (state == State.WIRELESS_DEBUGGING_OFF && isWirelessDebuggingOn(context) == true) start(context)
    }

    private fun waitForWirelessDebugging(context: Context) {
        set(State.WIRELESS_DEBUGGING_OFF)
        open(context, Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
    }

    /** Blocks; worker thread only. */
    private fun install(app: Context) {
        set(State.WORKING)
        val script = InstallerSource.reinstallAndReopenScript(
            apkPath = app.applicationInfo.sourceDir,
            relaunch = "${app.packageName}/dev.autobridge.MainActivity",
        )
        ReturnToSetup.mark(app)
        val ran = DuoScreenAdbOps.runShell(app, script, INSTALL_TIMEOUT_MS)
        // Still here, so the package was not replaced.
        ReturnToSetup.clear(app)
        StructuredLog.i(TAG, "self install over ADB: ${ran.result} ${ran.output.trim()}")
        when (ran.result) {
            DuoScreenAdbOps.Result.READY -> when {
                InstallerSource.isBlockedByUsbInstallSetting(ran.output) -> set(State.BLOCKED_BY_USB_INSTALL)
                else -> set(State.FAILED, ran.output.trim())
            }
            DuoScreenAdbOps.Result.NEEDS_PAIRING -> {
                set(State.PAIRING)
                main.post { DuoScreenAdbPairing.begin(app) { install(it) } }
            }
            DuoScreenAdbOps.Result.WIRELESS_DEBUGGING_OFF -> main.post { waitForWirelessDebugging(app) }
            DuoScreenAdbOps.Result.UNREACHABLE -> set(State.UNREACHABLE)
            DuoScreenAdbOps.Result.FAILED -> set(State.FAILED, DuoScreenAdbOps.lastError.orEmpty())
        }
    }

    private fun set(next: State, detail: String = "") {
        error = detail
        state = next
        main.post { onChange?.invoke() }
    }

    /** Null when this phone does not let an app read it. */
    private fun isWirelessDebuggingOn(context: Context): Boolean? =
        globalSetting(context, "adb_wifi_enabled")?.let { it == 1 }

    private fun globalSetting(context: Context, name: String): Int? =
        runCatching { Settings.Global.getInt(context.contentResolver, name) }.getOrNull()

    private fun open(context: Context, action: String) {
        runCatching { context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}
