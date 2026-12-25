package dev.autobridge.aareceiver

import java.io.ByteArrayInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WireTest {
    @Test fun `known protobuf bytes`() {
        // The two examples of the protobuf encoding documentation.
        assertArrayEquals(byteArrayOf(0x08, 0x96.toByte(), 0x01), proto { int(1, 150) })
        assertArrayEquals(byteArrayOf(0x12, 7) + "testing".toByteArray(), proto { string(2, "testing") })
    }

    @Test fun `round trip with negative and nested values`() {
        val message = ProtoMessage.parse(proto { int(1, -5); message(2) { bool(1, true); string(3, "ถนนสุขุมวิท") }; packed(4, listOf(23, 65536)) })
        assertEquals(-5, message.int(1))
        assertEquals("ถนนสุขุมวิท", message.message(2)?.string(3))
        assertNull(message.int(9))
    }

    @Test fun `damaged messages are refused, not read past`() {
        for (bad in listOf(byteArrayOf(0x12, 50, 1), byteArrayOf(0x08), byteArrayOf(0x08, -1), byteArrayOf(0x0B), byteArrayOf(0x00, 1), byteArrayOf(0x12, -1, -1, -1, -1, 7))) {
            assertThrows(ProtocolException::class.java) { ProtoMessage.parse(bad) }
        }
    }

    @Test fun `version request is the documented six-byte frame body`() {
        assertArrayEquals(byteArrayOf(0, 3, 0, 6, 0, 1, 0, 1, 0, 7), Frames.encode(AaMessage(0, 1, byteArrayOf(0, 1, 0, 7)), null))
    }

    @Test fun `a long message is split and joined, with channels interleaved`() {
        val big = ByteArray(40_000) { it.toByte() }
        val split = Frames.encode(AaMessage(5, 0, big), null)
        assertEquals("three frames, one total", 40_002 + 3 * 4 + 4, split.size)
        val firstEnd = 8 + Frames.MAX_PLAIN
        val between = Frames.encode(AaMessage(2, 0x8004, byteArrayOf(9)), null)
        val mixed = split.copyOfRange(0, firstEnd) + between + split.copyOfRange(firstEnd, split.size)
        val reader = MessageReader(ByteArrayInputStream(mixed)) { it }
        assertEquals(0x8004, reader.next()!!.type)
        val joined = reader.next()!!
        assertEquals(5, joined.channel)
        assertArrayEquals(big, joined.payload)
        assertNull(reader.next())
    }

    @Test fun `an absurd length is refused`() {
        val frame = byteArrayOf(5, 1, 0, 2, 0x7F, -1, -1, -1, 0, 0)
        assertThrows(ProtocolException::class.java) { MessageReader(ByteArrayInputStream(frame)) { it }.next() }
    }

    @Test fun `route messages, new and old`() {
        var info = NavigationReader.apply(NavigationInfo(), NavigationReader.STATE, proto { message(1) { message(1) { int(1, 8) }; message(2) { string(1, "Rama IV") } } })
        info = NavigationReader.apply(info, NavigationReader.POSITION, proto { message(1) { message(1) { int(1, 350); string(2, "350"); int(3, 1) } }; message(2) { string(2, "14:05") } })
        assertEquals(NavigationInfo(true, turn = Turn.RIGHT, road = "Rama IV", distanceMeters = 350, distanceText = "350 m", arrivalText = "14:05"), info)
        assertEquals("the route's end clears it", NavigationInfo(), NavigationReader.apply(info, NavigationReader.STATUS, proto { int(1, 2) }))
        val old = NavigationReader.apply(NavigationInfo(), NavigationReader.NEXT_TURN, proto { string(1, "A1"); int(2, 1); int(3, 4) })
        assertEquals(Turn.LEFT, old.turn)
        assertTrue(old.active)
    }
}
