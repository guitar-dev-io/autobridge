package dev.autobridge.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class VinMakeTest {
    private fun hex(text: String) = text.map { "%02X".format(it.code) }

    private fun can(vin: String): String {
        val bytes = listOf("49", "02", "01") + hex(vin)
        val lines = listOf(bytes.take(6)) + bytes.drop(6).chunked(7)
        return "014\r" + lines.withIndex().joinToString("\r") { (i, b) -> "$i: " + b.joinToString(" ") } + "\r\r"
    }

    @Test fun aCanAnswerNamesTheMake() {
        assertEquals("Toyota", VinMake.fromReply(can("MR0AA00A000000001")))
        assertEquals("Ford", VinMake.fromReply(can("MNBAA00A000000001")))
    }

    @Test fun anOlderBusSendsItFourCharactersAtATime() {
        val bytes = listOf("00", "00", "00") + hex("JHMAA00A000000001")
        val raw = bytes.chunked(4).withIndex().joinToString("\r") { (i, b) -> "49 02 0${i + 1} " + b.joinToString(" ") }
        assertEquals("Honda", VinMake.fromReply(raw))
    }

    @Test fun anUnknownOrMissingVinIsNotGuessed() {
        assertNull(VinMake.fromReply(can("ZZZAA00A000000001")))
        for (raw in listOf("", "NO DATA\r", "7F 09 11\r", "49 02 01\r", "49 02 01 4D 52\r")) assertNull(raw, VinMake.fromReply(raw))
    }

    @Test fun theLogNeverHoldsTheVin() {
        val text = VinMake.redacted(can("MR0AA00A000000001"))
        assertEquals("(VIN hidden, starts with MR0)", text)
        assertFalse(VinMake.redacted("49 02 01 4D 52 30\r").contains("4D"))
    }
}
