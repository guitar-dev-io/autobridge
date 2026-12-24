package dev.autobridge.virtualruntime

import android.app.Activity
import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process

/** Manifest entry only. [GuestComponentFactory] answers it with the guest's own Activity. */
class GuestPlaceholder : Activity()

/** The way into a slot's process. Same app only (not exported). */
open class SlotService : Service() {
    private val process by lazy { GuestProcess(application) }

    override fun onBind(intent: Intent): IBinder = process.binder

    override fun onUnbind(intent: Intent): Boolean {
        process.stop()
        return false
    }

    /**
     * The process ends with its guest: nothing the guest left behind (statics, threads, native
     * memory) reaches the next one. Posted, so the system first writes out pending preferences.
     */
    override fun onDestroy() {
        Handler(Looper.getMainLooper()).post { Process.killProcess(Process.myPid()) }
    }
}

class SlotService0 : SlotService()

class SlotService1 : SlotService()

internal val SLOT_SERVICES = listOf(SlotService0::class.java, SlotService1::class.java)

const val SLOT_COUNT = 2
