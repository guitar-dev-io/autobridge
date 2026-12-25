package dev.autobridge.input

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AoaHidTest {
    private data class Transfer(val type: Int, val request: Int, val value: Int, val index: Int, val data: ByteArray?)

    private class FakeDevice(private val version: Int = 2, private val failOn: Int = -1) : AoaTransport {
        val log = ArrayList<Transfer>()

        override fun control(requestType: Int, request: Int, value: Int, index: Int, data: ByteArray?): Int {
            log += Transfer(requestType, request, value, index, data?.copyOf())
            if (request == failOn) return -1
            if (request == AoaHidProtocol.GET_PROTOCOL) data!![0] = version.toByte()
            return data?.size ?: 0
        }

        fun sent(id: Int) = log.filter { it.request == AoaHidProtocol.SEND_HID_EVENT && it.value == id }
    }

    @Test
    fun registerSendsTheLengthThenTheDescriptorInOrder() {
        val device = FakeDevice()
        val descriptor = AoaHidReports.TOUCHSCREEN
        assertTrue(AoaHidProtocol(device).register(7, descriptor))
        val first = device.log.first()
        assertEquals(AoaHidProtocol.REGISTER_HID, first.request)
        assertEquals(0x40, first.type)
        assertEquals(7, first.value)
        assertEquals(descriptor.size, first.index)
        val pieces = device.log.drop(1)
        assertTrue(pieces.all { it.request == AoaHidProtocol.SET_HID_REPORT_DESC })
        assertEquals(pieces.runningFold(0) { at, piece -> at + piece.data!!.size }.dropLast(1), pieces.map { it.index })
        assertArrayEquals(descriptor, pieces.fold(ByteArray(0)) { all, piece -> all + piece.data!! })
    }

    @Test
    fun aFailedDescriptorUnregisters() {
        val device = FakeDevice(failOn = AoaHidProtocol.SET_HID_REPORT_DESC)
        assertFalse(AoaHidProtocol(device).register(7, AoaHidReports.MOUSE))
        assertEquals(AoaHidProtocol.UNREGISTER_HID, device.log.last().request)
    }

    @Test
    fun theBackendStaysOffByDefaultAndTalksToNothing() {
        val device = FakeDevice()
        val backend = AoaHidInputBackend(device, 1080, 2400, enabled = { false })
        assertFalse(backend.start())
        assertFalse(runBlocking { backend.tap(1f, 1f) })
        assertTrue(backend.capabilities.isEmpty())
        assertTrue(device.log.isEmpty())
    }

    @Test
    fun aDeviceWithoutAoa2IsUnsupported() {
        assertFalse(AoaHidInputBackend(FakeDevice(version = 1), 1080, 2400) { true }.start())
    }

    @Test
    fun aTapEndsWithTheFingerLifted() {
        val device = FakeDevice()
        val backend = AoaHidInputBackend(device, 1080, 2400) { true }
        assertTrue(backend.start())
        assertTrue(runBlocking { backend.tap(1079f, 2399f) })
        val reports = device.sent(1).map { it.data!! }
        assertEquals(UhidTouchReport.SIZE, reports.first().size)
        assertEquals(1, reports.first()[0].toInt())
        assertEquals(0, reports.last()[0].toInt())
        // Bottom right corner is the top of the logical range, little endian.
        assertArrayEquals(byteArrayOf(-1, 127, -1, 127), reports.last().copyOfRange(2, 6))
    }

    @Test
    fun backIsPressedAndReleasedOnce() {
        val device = FakeDevice()
        val backend = AoaHidInputBackend(device, 1080, 2400) { true }
        backend.start()
        assertTrue(runBlocking { backend.back() })
        assertEquals(listOf(listOf<Byte>(0x24, 0x02), listOf<Byte>(0, 0)), device.sent(2).map { it.data!!.toList() })
    }

    @Test
    fun reportSizesMatchTheirDescriptors() {
        assertEquals(8, AoaHidReports.keyboard(2, 4).size)
        assertEquals(3, AoaHidReports.mouse(1, 500, -500).size)
        assertArrayEquals(byteArrayOf(1, 127, -127), AoaHidReports.mouse(1, 500, -500))
        assertEquals(5, AoaHidReports.absolutePointer(1, 16_000, 40_000).size)
    }

    /** Bytes of the input report a descriptor declares: the sum of size x count over its Input items. */
    private fun declaredSize(descriptor: ByteArray): Int {
        var at = 0
        var size = 0
        var count = 0
        var bits = 0
        while (at < descriptor.size) {
            val item = descriptor[at].toInt() and 0xFF
            val length = if (item and 3 == 3) 4 else item and 3
            val value = (1..length).fold(0) { v, i -> v or ((descriptor[at + i].toInt() and 0xFF) shl (8 * (i - 1))) }
            when (item and 0xFC) {
                0x74 -> size = value
                0x94 -> count = value
                0x80 -> bits += size * count
            }
            at += 1 + length
        }
        assertEquals(0, bits % 8)
        return bits / 8
    }

    @Test
    fun everyDescriptorDeclaresTheReportWeSend() {
        assertEquals(AoaHidReports.keyboard(0).size, declaredSize(AoaHidReports.KEYBOARD))
        assertEquals(AoaHidReports.mouse(0, 0, 0).size, declaredSize(AoaHidReports.MOUSE))
        assertEquals(AoaHidReports.absolutePointer(0, 0, 0).size, declaredSize(AoaHidReports.ABSOLUTE_POINTER))
        assertEquals(AoaHidReports.consumer(0).size, declaredSize(AoaHidReports.CONSUMER))
        assertEquals(UhidTouchReport.SIZE, declaredSize(AoaHidReports.TOUCHSCREEN))
    }
}
