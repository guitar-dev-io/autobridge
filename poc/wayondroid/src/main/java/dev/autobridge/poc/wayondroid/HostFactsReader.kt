package dev.autobridge.poc.wayondroid

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.system.Os
import android.system.OsConstants

/** Reads [HostFacts] with no permission and changes nothing. */
object HostFactsReader {
    private const val LIMIT_FLAG = "settings_enable_monitor_phantom_procs"

    fun read(context: Context): HostFacts {
        val memory = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        return HostFacts(
            sdk = Build.VERSION.SDK_INT,
            abis = Build.SUPPORTED_ABIS.toList(),
            pageSize = Os.sysconf(OsConstants._SC_PAGESIZE),
            totalRamMb = memory.totalMem / (1024 * 1024),
            developerOptionsOn = globalSwitch(context, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED),
            adbOn = globalSwitch(context, Settings.Global.ADB_ENABLED),
            childLimitDisabled = childLimitDisabled(context),
        )
    }

    /** An absent setting has never been switched on; one the phone refuses to show is null. */
    private fun globalSwitch(context: Context, name: String): Boolean? =
        runCatching { Settings.Global.getInt(context.contentResolver, name, 0) != 0 }.getOrNull()

    /**
     * Only a readable "false" or "true" counts. An empty answer may mean unset or hidden, and the
     * two cannot be told apart from here, so it stays unknown.
     */
    private fun childLimitDisabled(context: Context): Boolean? {
        val setting = runCatching { Settings.Global.getString(context.contentResolver, LIMIT_FLAG) }.getOrNull()
        val property = runCatching {
            ProcessBuilder("/system/bin/getprop", "persist.sys.fflag.override.$LIMIT_FLAG")
                .start().inputStream.bufferedReader().use { it.readText().trim() }
        }.getOrNull()
        val values = listOfNotNull(property, setting)
        return when {
            "false" in values -> true
            "true" in values -> false
            else -> null
        }
    }
}
