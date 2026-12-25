package dev.autobridge.input

import android.util.Log
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * What the kernel's UHID driver is told: a touch screen of [FINGERS] fingers. The report layout
 * follows the touch screen of the Krajok project (MIT). Pure, so it is testable without a phone.
 */
object UhidTouchReport {
    const val FINGERS = 5
    const val SIZE = FINGERS * 6 + 1
    private const val MAX = 32_767
    private const val UHID_INPUT2 = 12
    private const val UHID_CREATE2 = 11
    private const val BUS_VIRTUAL = 6
    private const val DESCRIPTOR_SPACE = 4_096

    data class Finger(val id: Int, val down: Boolean, val x: Int, val y: Int)

    /** The phone's picture as it is held now; [rotation] is Surface.ROTATION_*. */
    data class Screen(val width: Int, val height: Int, val rotation: Int)

    /** A touch screen speaks of the panel as it is when the phone is upright, however it is held. */
    fun onPanel(x: Int, y: Int, screen: Screen): Pair<Int, Int> {
        val u = (x.toFloat() / (screen.width - 1).coerceAtLeast(1)).coerceIn(0f, 1f)
        val v = (y.toFloat() / (screen.height - 1).coerceAtLeast(1)).coerceIn(0f, 1f)
        val (px, py) = when (screen.rotation) {
            1 -> (1f - v) to u
            2 -> (1f - u) to (1f - v)
            3 -> v to (1f - u)
            else -> u to v
        }
        return (px * MAX).roundToInt() to (py * MAX).roundToInt()
    }

    fun inputEvent(fingers: List<Finger>, screen: Screen): ByteArray {
        val sent = fingers.take(FINGERS)
        val buffer = ByteBuffer.allocate(6 + SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(UHID_INPUT2).putShort(SIZE.toShort())
        sent.forEach { finger ->
            val (x, y) = onPanel(finger.x, finger.y, screen)
            buffer.put(if (finger.down) 1 else 0).put(finger.id.toByte())
            buffer.putShort(x.toShort()).putShort(y.toShort())
        }
        buffer.put(6 + SIZE - 1, sent.size.toByte())
        return buffer.array()
    }

    fun createEvent(name: String): ByteArray {
        val map = descriptor()
        val buffer = ByteBuffer.allocate(4 + 128 + 64 + 64 + 2 + 2 + 16 + DESCRIPTOR_SPACE)
            .order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(UHID_CREATE2).put(name.toByteArray().copyOf(128)).put(ByteArray(128))
        buffer.putShort(map.size.toShort()).putShort(BUS_VIRTUAL.toShort())
        // A product number of its own: Android 14 and later join devices that have the same one.
        buffer.putInt(0).putInt(0xAB).putInt(0).putInt(0).put(map)
        return buffer.array()
    }

    fun descriptor(): ByteArray {
        val finger = intArrayOf(
            0x05, 0x0D, 0x09, 0x22, 0xA1, 0x02,
            0x09, 0x42, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x01, 0x81, 0x02, // tip, 1 bit
            0x95, 0x07, 0x81, 0x03, // padding
            0x09, 0x51, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x01, 0x81, 0x02, // contact id
            0x05, 0x01, 0x26, 0xFF, 0x7F, 0x75, 0x10, 0x09, 0x30, 0x81, 0x02, 0x09, 0x31, 0x81, 0x02, // x, y
            0xC0
        )
        val all = intArrayOf(0x05, 0x0D, 0x09, 0x04, 0xA1, 0x01) +
            (1..FINGERS).flatMap { finger.asList() } +
            intArrayOf(0x05, 0x0D, 0x09, 0x54, 0x15, 0x00, 0x25, FINGERS, 0x75, 0x08, 0x95, 0x01, 0x81, 0x02, 0xC0)
        return ByteArray(all.size) { all[it].toByte() }
    }
}

/**
 * A touch screen the phone's own kernel makes, for phones that refuse injected touches even from
 * the shell user (HyperOS without "USB debugging (Security settings)"). Runs in the privileged
 * process: the shell user may open /dev/uhid, an app may not. The device goes away with the process.
 */
internal object UhidTouchScreen {
    private const val TAG = "AutoBridgeUhid"
    /** Android needs a moment to take up a new input device; touches sent before that are lost. */
    private const val SETTLE_MS = 1_200L

    private var device: FileOutputStream? = null
    private var readyAt = 0L

    @Synchronized
    fun open(): Boolean {
        if (device != null) return true
        return runCatching {
            FileOutputStream("/dev/uhid").also { it.write(UhidTouchReport.createEvent("AutoBridge Touch")) }
        }.onSuccess {
            device = it
            readyAt = android.os.SystemClock.uptimeMillis() + SETTLE_MS
        }.onFailure { Log.w(TAG, "No virtual touch screen", it) }.isSuccess
    }

    @Synchronized
    fun send(fingers: List<UhidTouchReport.Finger>): Boolean {
        if (!open()) return false
        if (android.os.SystemClock.uptimeMillis() < readyAt) return false
        val screen = screen() ?: return false
        return runCatching { device!!.write(UhidTouchReport.inputEvent(fingers, screen)) }
            .onFailure {
                Log.w(TAG, "Virtual touch screen lost", it)
                close()
            }.isSuccess
    }

    /** One finger from one place to another; a tap when both are the same. Blocks for [durationMs]. */
    fun stroke(fromX: Int, fromY: Int, toX: Int, toY: Int, durationMs: Long): Boolean {
        val steps = (durationMs / 10).toInt().coerceIn(1, 500)
        for (step in 0..steps) {
            val x = fromX + (toX - fromX) * step / steps
            val y = fromY + (toY - fromY) * step / steps
            if (!send(listOf(UhidTouchReport.Finger(0, true, x, y)))) return false
            Thread.sleep(durationMs.coerceAtLeast(10L) / steps)
        }
        return send(listOf(UhidTouchReport.Finger(0, false, toX, toY)))
    }

    @Synchronized
    fun close() {
        runCatching { device?.close() }
        device = null
    }

    private fun screen(): UhidTouchReport.Screen? = runCatching {
        val global = Class.forName("android.hardware.display.DisplayManagerGlobal")
        val info = global.getMethod("getDisplayInfo", Int::class.javaPrimitiveType!!)
            .invoke(global.getMethod("getInstance").invoke(null), 0)!!
        fun field(name: String) = info.javaClass.getField(name).getInt(info)
        UhidTouchReport.Screen(field("logicalWidth"), field("logicalHeight"), field("rotation"))
    }.onFailure { Log.w(TAG, "No display size", it) }.getOrNull()
}
