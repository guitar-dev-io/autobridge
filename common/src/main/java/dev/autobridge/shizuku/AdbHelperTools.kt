package dev.autobridge.shizuku

import android.os.IBinder

/**
 * Hands the phone controls of AutoBridge's own ADB helper from Duo Screen's module, which starts
 * the helper, to the touch backend in the app, which uses them. Neither module sees the other.
 */
object AdbHelperTools {
    /** What the helper creates in its own process; the same class Shizuku runs. */
    const val SERVICE_CLASS = "dev.autobridge.input.ShizukuTouchService"

    /** Null until a helper of this version has reached the app. */
    @Volatile
    var binder: IBinder? = null
        private set

    val isReady: Boolean get() = binder?.isBinderAlive == true

    private var listener: ((IBinder) -> Unit)? = null

    @Synchronized
    fun publish(tools: IBinder?) {
        binder = tools
        if (tools != null) listener?.invoke(tools)
    }

    /** [onTools] runs now when a helper is already there, and for each one that comes later. */
    @Synchronized
    fun listen(onTools: (IBinder) -> Unit) {
        listener = onTools
        binder?.takeIf { it.isBinderAlive }?.let(onTools)
    }
}
