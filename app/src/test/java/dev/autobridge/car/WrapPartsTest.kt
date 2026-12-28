package dev.autobridge.car

import org.junit.Assert.assertEquals
import org.junit.Test

class WrapPartsTest {
    private fun wrap(line: String, room: Int) = wrapParts(line, room.toFloat()) { it.length.toFloat() }

    @Test
    fun `a line that fits stays one line`() = assertEquals(listOf("Route 1 \u00b7 9 h"), wrap("Route 1 \u00b7 9 h", 40))

    @Test
    fun `a long line breaks between its parts and loses nothing`() {
        assertEquals(listOf("Route 1 \u00b7 10 h", "948 km \u00b7 offline"), wrap("Route 1 \u00b7 10 h \u00b7 948 km \u00b7 offline", 18))
    }

    @Test
    fun `a part longer than the room keeps a line of its own`() =
        assertEquals(listOf("Waiting for GPS", "9 h"), wrap("Waiting for GPS \u00b7 9 h", 5))
}
