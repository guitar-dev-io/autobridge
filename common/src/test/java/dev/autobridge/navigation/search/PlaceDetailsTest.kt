package dev.autobridge.navigation.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaceDetailsTest {
    private fun at(hour: Int, minute: Int = 0) = hour * 60 + minute

    @Test fun openAndClosedThroughTheWeek() {
        val text = "Mo-Fr 08:00-12:00,13:00-17:00; Sa 10:00-22:00; PH off"
        assertEquals(true, OpeningHours.isOpen(text, 0, at(8)))
        assertEquals(false, OpeningHours.isOpen(text, 0, at(12, 30)))
        assertEquals(false, OpeningHours.isOpen(text, 0, at(17)))
        assertEquals(true, OpeningHours.isOpen(text, 5, at(21, 59)))
        assertEquals(false, OpeningHours.isOpen(text, 6, at(12)))
        assertEquals(true, OpeningHours.isOpen("24/7", 6, at(3)))
        assertEquals(true, OpeningHours.isOpen("10:00-22:00", 3, at(11)))
        assertEquals(false, OpeningHours.isOpen("Mo-Su 09:00-18:00; We off", 2, at(11)))
        assertEquals(true, OpeningHours.isOpen("Sa-Mo 09:00-18:00", 6, at(11)))
    }

    @Test fun aBarIsStillOpenAfterMidnight() {
        assertEquals(true, OpeningHours.isOpen("Fr 18:00-02:00", 5, at(1)))
        assertEquals(false, OpeningHours.isOpen("Fr 18:00-02:00", 4, at(1)))
        assertEquals(true, OpeningHours.isOpen("Su 18:00-26:00", 0, at(1)))
    }

    @Test fun whatIsNotUnderstoodIsNotGuessed() {
        for (text in listOf("Apr-Oct 10:00-18:00", "sunrise-sunset", "Mo-Fr 08:00+", "by appointment", "Mo[1] 10:00-12:00", "Mo-Fr")) {
            assertNull(text, OpeningHours.isOpen(text, 0, at(11)))
        }
    }

    @Test fun readInTheUsersLanguage() {
        assertEquals("จ.-ศ. 08:00-17:00\nPH ปิด", OpeningHours.readable("Mo-Fr 08:00-17:00; PH off", mapOf("Mo" to "จ.", "Fr" to "ศ.", "off" to "ปิด")))
    }

    @Test fun onlyAWebAddressIsALink() {
        fun of(tags: String) = PlaceDetails.parse("""[{"osm_id":1,"extratags":$tags}]""")!!
        assertEquals(PlaceDetails("24/7", "+66 2 610 8000", "https://siam.test"),
            of("""{"opening_hours":"24/7","contact:phone":"+66 2 610 8000; +66 2 1","website":"siam.test"}"""))
        assertNull(of("""{"website":"intent://x#Intent;end"}""").website)
        assertNull(of("""{"website":"javascript:alert(1)"}""").website?.takeIf { it.startsWith("javascript") })
        assertTrue(of("null").isEmpty)
        assertNull(PlaceDetails.parse("[]"))
        assertNull(PlaceDetails.parse("<html>"))
    }
}
