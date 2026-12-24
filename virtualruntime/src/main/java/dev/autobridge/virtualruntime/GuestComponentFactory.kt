package dev.autobridge.virtualruntime

import android.app.Activity
import android.app.AppComponentFactory
import android.content.Intent

/**
 * The public hook the system offers for "which object is this activity": the placeholder is
 * answered with the guest's own Activity. The host app names it in `android:appComponentFactory`.
 */
class GuestComponentFactory : AppComponentFactory() {
    override fun instantiateActivity(cl: ClassLoader, className: String, intent: Intent?): Activity =
        next?.takeIf { className == GuestPlaceholder::class.java.name }?.invoke()
            ?: super.instantiateActivity(cl, className, intent)

    internal companion object {
        /** Set by [GuestProcess] around the one call that creates a guest. Main thread only. */
        var next: (() -> Activity)? = null
    }
}
