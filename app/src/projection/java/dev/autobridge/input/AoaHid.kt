package dev.autobridge.input

import android.content.Context
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager

/**
 * HID over Android Open Accessory 2.0: the **USB host** registers HID devices on an attached Android
 * device with vendor control requests and then sends it input reports. The receiving device needs no
 * Developer options or ADB.
 *
 * The role decides everything. A phone connected to a car by cable is the USB *accessory* (the
 * device side), so AutoBridge on that phone cannot send HID to itself. This code is only usable
 * when AutoBridge runs on a second Android device that is the host of the phone to be controlled,
 * and input then lands on that phone's own screen, never on a chosen VirtualDisplay.
 */
enum class UsbRole {
    /** A USB host has put this phone into accessory mode (a head unit, or the DHU with `--usb`). */
    ACCESSORY,
    /** This device is the USB host of something. */
    HOST,
    NONE;

    companion object {
        fun detect(context: Context): UsbRole {
            val usb = context.getSystemService(UsbManager::class.java) ?: return NONE
            return when {
                !usb.accessoryList.isNullOrEmpty() -> ACCESSORY
                usb.deviceList.isNotEmpty() -> HOST
                else -> NONE
            }
        }
    }
}

/** One control transfer on endpoint 0; returns the bytes moved, or a negative number. */
fun interface AoaTransport {
    fun control(requestType: Int, request: Int, value: Int, index: Int, data: ByteArray?): Int
}

/** [AoaTransport] over an opened device. Opening it takes Android's own per-device USB prompt. */
class UsbAoaTransport(private val connection: UsbDeviceConnection) : AoaTransport {
    override fun control(requestType: Int, request: Int, value: Int, index: Int, data: ByteArray?): Int =
        connection.controlTransfer(requestType, request, value, index, data, data?.size ?: 0, TIMEOUT_MS)

    private companion object {
        const val TIMEOUT_MS = 1_000
    }
}

/** The AOA 2.0 HID requests. */
class AoaHidProtocol(private val transport: AoaTransport) {
    companion object {
        const val GET_PROTOCOL = 51
        const val REGISTER_HID = 54
        const val UNREGISTER_HID = 55
        const val SET_HID_REPORT_DESC = 56
        const val SEND_HID_EVENT = 57

        /** bmRequestType: vendor request, device to host and host to device. */
        const val VENDOR_IN = 0xC0
        const val VENDOR_OUT = 0x40

        /** A descriptor goes in pieces no larger than endpoint 0's full-speed packet. */
        private const val CHUNK = 64
    }

    /** The AOA version the device speaks; HID needs 2. 0 when it does not answer. */
    fun protocolVersion(): Int {
        val reply = ByteArray(2)
        if (transport.control(VENDOR_IN, GET_PROTOCOL, 0, 0, reply) != reply.size) return 0
        return (reply[0].toInt() and 0xFF) or ((reply[1].toInt() and 0xFF) shl 8)
    }

    fun register(id: Int, descriptor: ByteArray): Boolean {
        if (transport.control(VENDOR_OUT, REGISTER_HID, id, descriptor.size, null) < 0) return false
        var offset = 0
        while (offset < descriptor.size) {
            val chunk = descriptor.copyOfRange(offset, minOf(offset + CHUNK, descriptor.size))
            if (transport.control(VENDOR_OUT, SET_HID_REPORT_DESC, id, offset, chunk) != chunk.size) {
                unregister(id)
                return false
            }
            offset += chunk.size
        }
        return true
    }

    fun send(id: Int, report: ByteArray): Boolean =
        transport.control(VENDOR_OUT, SEND_HID_EVENT, id, 0, report) == report.size

    fun unregister(id: Int): Boolean = transport.control(VENDOR_OUT, UNREGISTER_HID, id, 0, null) >= 0
}

/** Report descriptors and reports for the HID devices the experiment registers. */
object AoaHidReports {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    /** Boot keyboard: modifiers, reserved, six key usages. */
    val KEYBOARD: ByteArray = bytes(
        0x05, 0x01, 0x09, 0x06, 0xA1, 0x01,
        0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
        0x95, 0x01, 0x75, 0x08, 0x81, 0x01,
        0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65, 0x19, 0x00, 0x29, 0x65, 0x81, 0x00,
        0xC0
    )

    /** Three-button relative mouse. */
    val MOUSE: ByteArray = bytes(
        0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x09, 0x01, 0xA1, 0x00,
        0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01, 0x95, 0x03, 0x75, 0x01, 0x81, 0x02,
        0x95, 0x01, 0x75, 0x05, 0x81, 0x01,
        0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x02, 0x81, 0x06,
        0xC0, 0xC0
    )

    /** Mouse with absolute X/Y in 0..32767. */
    val ABSOLUTE_POINTER: ByteArray = bytes(
        0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x09, 0x01, 0xA1, 0x00,
        0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01, 0x95, 0x03, 0x75, 0x01, 0x81, 0x02,
        0x95, 0x01, 0x75, 0x05, 0x81, 0x01,
        0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x15, 0x00, 0x26, 0xFF, 0x7F, 0x75, 0x10, 0x95, 0x02, 0x81, 0x02,
        0xC0, 0xC0
    )

    /** Consumer control with one 16-bit usage, for Back and Home. */
    val CONSUMER: ByteArray = bytes(
        0x05, 0x0C, 0x09, 0x01, 0xA1, 0x01,
        0x15, 0x00, 0x26, 0xFF, 0x03, 0x19, 0x00, 0x2A, 0xFF, 0x03, 0x75, 0x10, 0x95, 0x01, 0x81, 0x00,
        0xC0
    )

    const val CONSUMER_HOME = 0x223
    const val CONSUMER_BACK = 0x224

    fun keyboard(modifiers: Int, vararg usages: Int): ByteArray = ByteArray(8).also { report ->
        report[0] = modifiers.toByte()
        usages.take(6).forEachIndexed { index, usage -> report[2 + index] = usage.toByte() }
    }

    fun mouse(buttons: Int, dx: Int, dy: Int): ByteArray =
        bytes(buttons and 0x07, dx.coerceIn(-127, 127), dy.coerceIn(-127, 127))

    /** [x]/[y] already scaled to 0..32767. */
    fun absolutePointer(buttons: Int, x: Int, y: Int): ByteArray {
        val cx = x.coerceIn(0, 32_767)
        val cy = y.coerceIn(0, 32_767)
        return bytes(buttons and 0x07, cx, cx shr 8, cy, cy shr 8)
    }

    fun consumer(usage: Int): ByteArray = bytes(usage, usage shr 8)

    /**
     * The experimental touch screen: the same descriptor and report the Shizuku UHID path uses
     * ([UhidTouchReport]), without its 6-byte UHID header.
     */
    val TOUCHSCREEN: ByteArray get() = UhidTouchReport.descriptor()

    fun touch(fingers: List<UhidTouchReport.Finger>, width: Int, height: Int): ByteArray =
        UhidTouchReport.inputEvent(fingers, UhidTouchReport.Screen(width, height, 0))
            .copyOfRange(6, 6 + UhidTouchReport.SIZE)
}
