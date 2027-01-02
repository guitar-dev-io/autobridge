package dev.autobridge.projection

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.duoscreen.R as DuoR
import dev.autobridge.duoscreen.system.DuoScreenAdbOps
import dev.autobridge.duoscreen.system.DuoScreenAdbPairing

/**
 * Connects AutoBridge's own ADB helper for the mirror's screen-off and touch, without Shizuku.
 * It has no page of its own: it says what is missing, opens it, and closes. When that was Wireless
 * debugging it stays behind the settings and carries on by itself once the user is back.
 */
class AdbHelperActivity : Activity() {
    private var waitingForWirelessDebugging = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState?.getBoolean(STATE_WAITING) == true) {
            // Made again after the process ended behind the settings: start over from here.
            connect()
            return
        }
        // The pairing code is typed into a notification.
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            if (savedInstanceState == null) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        } else {
            connect()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_WAITING, waitingForWirelessDebugging)
    }

    override fun onRestart() {
        super.onRestart()
        if (!waitingForWirelessDebugging) return
        waitingForWirelessDebugging = false
        if (Settings.Global.getInt(contentResolver, "adb_wifi_enabled", 0) == 1) connect() else finish()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) = connect()

    private fun connect() {
        say(getString(DuoR.string.duo_screen_adb_connecting), long = false)
        DuoScreenAdbOps.startAsync(this) { result ->
            when (result) {
                DuoScreenAdbOps.Result.READY -> say(getString(R.string.adb_helper_ready))
                DuoScreenAdbOps.Result.NEEDS_PAIRING -> {
                    say(getString(DuoR.string.duo_screen_adb_needs_pairing))
                    DuoScreenAdbPairing.begin(this)
                }
                DuoScreenAdbOps.Result.WIRELESS_DEBUGGING_OFF -> {
                    say(getString(R.string.adb_helper_wireless_off))
                    waitingForWirelessDebugging = !isDestroyed && runCatching {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                    }.isSuccess
                }
                DuoScreenAdbOps.Result.UNREACHABLE ->
                    say(getString(DuoR.string.duo_screen_adb_unreachable))
                DuoScreenAdbOps.Result.FAILED ->
                    say(getString(DuoR.string.duo_screen_adb_failed, DuoScreenAdbOps.lastError.orEmpty()))
            }
            if (!waitingForWirelessDebugging) finish()
        }
    }

    private fun say(text: String, long: Boolean = true) =
        Toast.makeText(applicationContext, text, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()

    private companion object {
        const val STATE_WAITING = "waiting"
    }
}
