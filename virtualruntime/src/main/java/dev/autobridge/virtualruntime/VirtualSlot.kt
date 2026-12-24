package dev.autobridge.virtualruntime

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.view.MotionEvent
import android.view.Surface

/**
 * One guest instance seen from the host process: its display, its process and its touch channel.
 * Ordinary app permissions only. Main thread only.
 */
class VirtualSlot(
    private val context: Context,
    val index: Int,
    private val onEvent: (String) -> Unit,
) {
    init {
        require(index in 0 until SLOT_COUNT)
    }

    private var display: VirtualDisplay? = null
    private var remote: Messenger? = null
    private var bound = false
    private var pending: Bundle? = null

    val displayId: Int get() = display?.display?.displayId ?: -1

    private val events = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) = onEvent(msg.data.getString("text").orEmpty())
    })

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            remote = Messenger(service)
            val args = pending ?: return
            send(Message.obtain(null, GuestProcess.MSG_START).apply { data = args; replyTo = events })
        }

        override fun onServiceDisconnected(name: ComponentName) {
            remote = null
            onEvent("process died")
        }
    }

    fun start(apk: GuestApk, surface: Surface?, width: Int, height: Int, dpi: Int) {
        stop()
        val manager = context.getSystemService(DisplayManager::class.java)
        // Private, own content only: the one kind of display an app may create with no permission.
        val created = manager.createVirtualDisplay(
            "vr$index", width, height, dpi, surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
        )
        display = created
        pending = Bundle().apply {
            putString(GuestProcess.EXTRA_APK, apk.file.path)
            putInt(GuestProcess.EXTRA_SLOT, index)
            putInt(GuestProcess.EXTRA_DISPLAY, created.display.displayId)
        }
        bound = context.bindService(Intent(context, SLOT_SERVICES[index]), connection, Context.BIND_AUTO_CREATE)
        onEvent(if (bound) "asked for display ${created.display.displayId}" else "slot service did not bind")
    }

    /** Null while the car surface is away; the guest is stopped, not killed. */
    fun setSurface(surface: Surface?) {
        display?.surface = surface
    }

    fun resize(width: Int, height: Int, dpi: Int) {
        display?.resize(width, height, dpi)
    }

    /** [event] in display pixels. The caller keeps ownership. */
    fun touch(event: MotionEvent) {
        send(Message.obtain(null, GuestProcess.MSG_TOUCH, event))
    }

    fun stop() {
        send(Message.obtain(null, GuestProcess.MSG_STOP))
        if (bound) context.unbindService(connection)
        bound = false
        pending = null
        remote = null
        display?.release()
        display = null
    }

    private fun send(message: Message) {
        runCatching { remote?.send(message) }
    }
}
