package dev.autobridge.virtualruntime

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import java.io.File
import java.io.InputStream

/** An APK the runtime agreed to run. [trusted] is the only way to make one from an untrusted file. */
class GuestApk private constructor(
    val file: File,
    val packageName: String,
    val activity: String,
    val theme: Int,
) {
    companion object {
        /**
         * Copies the APK into private storage and accepts it only when it carries this app's own
         * signature: a guest runs with every permission this app holds, so anything else would be
         * handing the app over. Read-only, because Android 14 refuses to load writable dex.
         */
        fun import(context: Context, name: String, source: InputStream): GuestApk {
            val dir = File(context.codeCacheDir, "vr").apply { mkdirs() }
            val file = File(dir, "$name.apk")
            file.delete()
            file.outputStream().use { out -> source.use { it.copyTo(out) } }
            file.setReadOnly()
            return try {
                trusted(context, file)
            } catch (e: Exception) {
                file.delete()
                throw e
            }
        }

        internal fun trusted(context: Context, file: File): GuestApk {
            val pm = context.packageManager
            val flags = PackageManager.GET_ACTIVITIES or PackageManager.GET_SIGNING_CERTIFICATES
            val info = requireNotNull(pm.getPackageArchiveInfo(file.path, flags)) { "not an APK" }
            val own = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val signers = info.signers()
            require(signers.isNotEmpty() && signers == own.signers()) { "not signed by this app's key" }
            // An archive does not expose intent filters, so the first exported activity stands in
            // for the launcher one.
            val main = requireNotNull(info.activities?.firstOrNull { it.exported }) { "no activity" }
            val theme = main.theme.takeIf { it != 0 } ?: info.applicationInfo?.theme ?: 0
            return GuestApk(file, info.packageName, main.name, theme)
        }

        private fun PackageInfo.signers(): Set<Signature> =
            signingInfo?.apkContentsSigners?.toSet().orEmpty()
    }
}
