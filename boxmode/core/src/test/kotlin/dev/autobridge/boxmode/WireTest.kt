package dev.autobridge.boxmode

import dev.autobridge.boxmode.wire.FrameReader
import dev.autobridge.boxmode.wire.FrameWriter
import dev.autobridge.boxmode.wire.Frames
import dev.autobridge.boxmode.wire.ProtoMessage
import dev.autobridge.boxmode.wire.ProtoWriter
import dev.autobridge.boxmode.wire.ProtocolException
import dev.autobridge.boxmode.wire.RecordCipher
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream

class WireTest {
    /** Not a cipher: marks the payload, so a test can see that it went through. */
    private val xor = object : RecordCipher {
        private fun flip(data: ByteArray) = ByteArray(data.size) { (data[it].toInt() xor 0x5A).toByte() }
        override fun seal(plain: ByteArray, offset: Int, length: Int) = flip(plain.copyOfRange(offset, offset + length))
        override fun open(record: ByteArray) = flip(record)
    }

    @Test fun `proto matches the documented encoding`() {
        // The protobuf documentation's own examples: field 1 = 150, field 2 = "testing".
        assertArrayEquals(byteArrayOf(0x08, 0x96.toByte(), 0x01), ProtoWriter().int(1, 150).toByteArray())
        assertArrayEquals(byteArrayOf(0x12, 0x07) + "testing".toByteArray(), ProtoWriter().string(2, "testing").toByteArray())
    }

    @Test fun `proto round trip`() {
        val message = ProtoMessage.parse(
            ProtoWriter().int(1, -3).long(2, Long.MAX_VALUE).message(3) { int(1, 7) }.message(3) { int(1, 8) }
                .packedInts(4, listOf(1, 300)).int(4, 5).toByteArray()
        )
        assertEquals(-3, message.int(1))
        assertEquals(Long.MAX_VALUE, message.long(2))
        assertEquals(listOf(7, 8), message.messages(3).map { it.int(1) })
        assertEquals(listOf(1, 300, 5), message.ints(4))
        assertEquals(null, message.int(99))
    }

    @Test fun `broken proto is refused, not misread`() {
        listOf(byteArrayOf(0x08), byteArrayOf(0x12, 0x7F, 1), byteArrayOf(0x0B), ByteArray(12) { -1 }).forEach {
            assertThrows(ProtocolException::class.java) { ProtoMessage.parse(it) }
        }
    }

    @Test fun `small and fragmented messages survive the trip`() {
        for (size in listOf(2, 100, Frames.MAX_CHUNK, Frames.MAX_CHUNK + 1, 3 * Frames.MAX_CHUNK, 200_000)) {
            val plain = ByteArray(size) { (it * 31).toByte() }
            val out = ByteArrayOutputStream()
            FrameWriter(out) { xor }.write(4, false, true, plain)
            val read = FrameReader(ByteArrayInputStream(out.toByteArray())) { xor }.read()
            assertEquals(4, read.channel)
            assertTrue(read.encrypted)
            assertArrayEquals(plain.copyOfRange(2, size), read.body)
        }
    }

    @Test fun `every frame is one write`() {
        val sizes = ArrayList<Int>()
        val out = object : OutputStream() {
            override fun write(b: Int) = error("byte by byte")
            override fun write(b: ByteArray, off: Int, len: Int) { sizes += len }
        }
        FrameWriter(out) { null }.write(1, false, false, ByteArray(Frames.MAX_CHUNK + 10))
        assertEquals(listOf(Frames.MAX_CHUNK + 8, 14), sizes)
    }

    @Test fun `one clear fragment makes the message clear`() {
        val first = byteArrayOf(1, (Frames.FIRST or Frames.ENCRYPTED).toByte(), 0, 2, 0, 0, 0, 4) + xor.seal(byteArrayOf(0, 5), 0, 2)
        val last = byteArrayOf(1, Frames.LAST.toByte(), 0, 2, 9, 9)
        assertFalse(FrameReader(ByteArrayInputStream(first + last)) { xor }.read().encrypted)
    }

    @Test fun `broken framing throws`() {
        fun read(vararg bytes: Int) = FrameReader(ByteArrayInputStream(ByteArray(bytes.size) { bytes[it].toByte() })) { null }.read()
        assertThrows(ProtocolException::class.java) { read(1, Frames.LAST, 0, 2, 0, 0) } // continuation first
        assertThrows(ProtocolException::class.java) { read(1, 3, 0, 1, 0) } // no id
        assertThrows(ProtocolException::class.java) { read(1, 1, 0, 0, 0x7F, 0, 0, 0) } // absurd size
        assertThrows(ProtocolException::class.java) { read(1, 1 or 2 or 8, 0, 2, 0, 0) } // encrypted too early
        assertThrows(ProtocolException::class.java) { read(1, 1, 0, 3, 0, 0, 0, 2, 0, 0, 0) } // longer than declared
    }
}
