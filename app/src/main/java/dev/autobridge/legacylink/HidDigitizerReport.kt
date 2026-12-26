package dev.autobridge.legacylink

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Reads the multi-touch digitizer report that [dev.autobridge.input.UhidTouchReport] writes: five
 * slots of (tip, id, x, y) and a contact count.
 *
 * This is for the simulator and tests only. With real hardware Android's kernel and input stack
 * parse whatever report format the head unit declares, and an app sees MotionEvents, never bytes.
 */
object HidDigitizerReport {
    private const val SLOT = 6
    private const val SLOTS = 5
    private const val BODY = SLOTS * SLOT + 1
    private const val UHID_HEADER = 6
    private const val MAX = 32_767f

    /** The contacts in [report] (with or without the 6-byte UHID header), or null if it is not one. */
    fun decode(report: ByteArray): List<Contact>? {
        val offset = when (report.size) {
            BODY -> 0
            UHID_HEADER + BODY -> UHID_HEADER
            else -> return null
        }
        val buffer = ByteBuffer.wrap(report).order(ByteOrder.LITTLE_ENDIAN)
        val count = report[offset + BODY - 1].toInt()
        if (count !in 0..SLOTS) return null
        return (0 until count).map { slot ->
            val at = offset + slot * SLOT
            Contact(
                id = report[at + 1].toInt() and 0x7F,
                x = (buffer.getShort(at + 2).toInt() / MAX).coerceIn(0f, 1f),
                y = (buffer.getShort(at + 4).toInt() / MAX).coerceIn(0f, 1f),
                down = report[at].toInt() and 1 == 1,
            )
        }
    }

    fun decodeHex(hex: String): List<Contact>? {
        if (hex.length % 2 != 0 || hex.length > 256) return null
        val bytes = hex.chunked(2).map { it.toIntOrNull(16)?.toByte() ?: return null }
        return decode(bytes.toByteArray())
    }
}
