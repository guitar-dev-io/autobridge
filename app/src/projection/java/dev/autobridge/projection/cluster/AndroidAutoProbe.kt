package dev.autobridge.projection.cluster

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import dev.autobridge.logging.StructuredLog

/**
 * What the Android Auto installed here allows, asked of the package manager rather than guessed
 * from a version number.
 *
 * To receive on the same phone, Android Auto has to be told to connect to this app. The only entry
 * an ordinary app could use is an activity of Android Auto's own; Google stopped exporting it
 * around version 17.4, and nothing short of root brings it back.
 */
data class AndroidAutoProbe(val version: String?, val selfStart: SelfStart) {
    enum class SelfStart { AVAILABLE, BLOCKED, NOT_INSTALLED }

    companion object {
        const val PACKAGE = "com.google.android.projection.gearhead"
        private const val TRIGGER = "com.google.android.apps.auto.wireless.setup.service.impl.WirelessStartupActivity"

        fun of(context: Context): AndroidAutoProbe {
            val pm = context.packageManager
            val version = runCatching { pm.getPackageInfo(PACKAGE, 0).versionName }
                .getOrElse { return AndroidAutoProbe(null, SelfStart.NOT_INSTALLED) }
            val open = runCatching {
                pm.getActivityInfo(ComponentName(PACKAGE, TRIGGER), PackageManager.MATCH_DISABLED_COMPONENTS)
            }.getOrNull()?.let { it.exported && it.permission == null && it.enabled } == true
            return AndroidAutoProbe(version, if (open) SelfStart.AVAILABLE else SelfStart.BLOCKED)
        }

        /** Asks Android Auto to connect to [port] on this phone. False when it did not take it. */
        fun startSelfProjection(context: Context, port: Int): Boolean = runCatching {
            context.startActivity(
                Intent().setComponent(ComponentName(PACKAGE, TRIGGER))
                    .putExtra("PARAM_HOST_ADDRESS", "127.0.0.1")
                    .putExtra("PARAM_SERVICE_PORT", port)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure { StructuredLog.w("AutoBridgeCluster", "Self projection refused: ${it.javaClass.simpleName}") }.isSuccess
    }
}
