package dev.autobridge.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DtcDatabaseTest {
    @Test fun linesBecomeCodesAndTheHeaderAndJunkAreSkipped() {
        val map = DtcDatabase.parse(
            "CODE,DESCRIPTION\nP0133,O2 Sensor Circuit Slow Response\n\nnot a line\nP0000,No Fault\nu0100, Lost Communication With ECM/PCM A \n"
        )
        assertEquals("O2 Sensor Circuit Slow Response", map["P0133"])
        assertEquals("Lost Communication With ECM/PCM A", map["U0100"])
        assertNull(map["P0000"])
        assertEquals(2, map.size)
    }

    @Test fun aDescriptionKeepsItsOwnCommas() {
        assertEquals("A, B and C", DtcDatabase.parse("P0100,A, B and C")["P0100"])
    }

    @Test fun theShippedListLoadsAndCoversTheCommonCodes() {
        val file = listOf("src/main/assets/dtc/ford_dtc_codes.csv", "app/src/main/assets/dtc/ford_dtc_codes.csv")
            .map(::File).first { it.exists() }
        val map = DtcDatabase.parse(file.readText())
        assertTrue("expected about 700 codes, got ${map.size}", map.size > 600)
        for (code in listOf("P0133", "P0300", "P0401", "P0420", "U0100")) {
            assertTrue("$code is missing", map.containsKey(code))
        }
        assertTrue(map.keys.all { it.length == 5 })
    }

    private fun asset(name: String) = listOf("src/main/assets/dtc/$name", "app/src/main/assets/dtc/$name")
        .map(::File).first { it.exists() }.readText()

    private val shipped by lazy {
        DtcDatabase.Lists(DtcDatabase.parseGeneric(asset("generic_dtc_codes.csv")), DtcDatabase.parse(asset("ford_dtc_codes.csv")))
    }

    @Test fun theGenericListIsWholeAndHoldsOnlySharedCodes() {
        val map = DtcDatabase.parseGeneric(asset("generic_dtc_codes.csv"))
        assertEquals(2863, map.size)
        for (code in map.keys) assertTrue("$code is a maker's own", Dtc(code, false).generic)
    }

    @Test fun aStandardCodeIsExplainedOnAnyMakeWithItsUrgency() {
        for (make in listOf(null, "Toyota", "Ford")) {
            val info = shipped.lookup("P0420", make)!!
            assertTrue(info.description.contains("Catalytic"))
            assertEquals(DtcUrgency.LOW, info.urgency)
        }
    }

    @Test fun fordsOwnCodesAreExplainedOnlyOnAFord() {
        assertEquals("Mass Air Flow Sensor Intermittent", shipped.lookup("P1100", "Ford")!!.description)
        assertNull(shipped.lookup("P1100", "Toyota"))
        assertNull(shipped.lookup("P1100", null))
    }
}
