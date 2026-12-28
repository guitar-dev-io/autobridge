package dev.autobridge.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Texts modelled on Google Maps notifications in English and Thai; not captured from a device. */
class NavTextParserTest {
    private fun parse(vararg fields: String) = NavTextParser.parse(NavProviderId.GOOGLE_MAPS, fields.toList())

    @Test fun englishTurnWithSummary() {
        val info = parse("220 m", "Turn left onto Sukhumvit Rd", "15 min · 6.2 km · 5:45 PM ETA")!!
        assertEquals(Maneuver.TURN_LEFT, info.maneuver)
        assertEquals(220.0, info.nextDistance!!.meters, 0.1)
        assertEquals("Sukhumvit Rd", info.roadName)
        assertEquals(6200.0, info.remainingDistance!!.meters, 0.1)
        assertEquals(900L, info.remainingDurationSec)
        assertEquals("5:45 PM", info.etaText)
    }

    @Test fun thaiTurnWithSummary() {
        val info = parse("350 ม. - เลี้ยวขวาเข้าสู่ ถนนพระราม 4", "1 ชม. 5 นาที · 42 กม. · ถึง 17:45 น.")!!
        assertEquals(Maneuver.TURN_RIGHT, info.maneuver)
        assertEquals(350.0, info.nextDistance!!.meters, 0.1)
        assertEquals("ถนนพระราม 4", info.roadName)
        assertEquals(42000.0, info.remainingDistance!!.meters, 0.1)
        assertEquals(3900L, info.remainingDurationSec)
        assertEquals("17:45 น.", info.etaText)
    }

    @Test fun thaiArrivalAsMapsPostsIt() {
        val info = parse("เลี้ยวขวา เข้าสู่ ซ. ลาดพร้าว 126", "ไปถึง 02:03 น.")!!
        assertEquals("02:03 น.", info.etaText)
    }

    // The first step of a trip has a road and an arrival time, but no turn or distance yet.
    @Test fun headTowardStepIsShownAsStraightAhead() {
        for (title in listOf("Head toward ซ. ลาดพร้าว 126", "มุ่งหน้าไปยัง ซ. ลาดพร้าว 126", "มุ่งสู่ ซ. ลาดพร้าว 126")) {
            val info = parse(title, "ไปถึง 02:08 น.")!!
            assertEquals(title, Maneuver.STRAIGHT, info.maneuver)
            assertEquals(title, "ซ. ลาดพร้าว 126", info.roadName)
            assertEquals(title, "02:08 น.", info.etaText)
        }
    }

    @Test fun maneuvers() {
        mapOf(
            "Continue straight" to Maneuver.STRAIGHT, "ตรงไป" to Maneuver.STRAIGHT,
            "Make a U-turn" to Maneuver.UTURN, "กลับรถ" to Maneuver.UTURN,
            "Slight left" to Maneuver.SLIGHT_LEFT, "เบี่ยงขวา" to Maneuver.SLIGHT_RIGHT,
            "Sharp right" to Maneuver.SHARP_RIGHT, "Keep left at the fork" to Maneuver.KEEP_LEFT,
            "ชิดขวา" to Maneuver.KEEP_RIGHT, "Take exit 12" to Maneuver.EXIT,
            "Turn left to reach your destination" to Maneuver.TURN_LEFT,
            "Your destination is on the right" to Maneuver.DESTINATION,
            "Turn right onto Left Bank Rd" to Maneuver.TURN_RIGHT
        ).forEach { (text, expected) -> assertEquals(text, expected, NavTextParser.maneuver(text)) }
        assertNull(NavTextParser.maneuver("Head north"))
    }

    @Test fun roundaboutExitInBothLanguages() {
        assertEquals(2, parse("100 m", "At the roundabout, take the 2nd exit")!!.roundaboutExit)
        val thai = parse("100 ม.", "ที่วงเวียน ใช้ทางออกที่ 3")!!
        assertEquals(Maneuver.ROUNDABOUT, thai.maneuver)
        assertEquals(3, thai.roundaboutExit)
    }

    @Test fun bareRoadNameIsNotGivenAManeuver() {
        val info = parse("1.2 km", "Rama IV Rd")!!
        assertNull(info.maneuver)
        assertEquals("Rama IV Rd", info.roadName)
        assertNull(info.etaText)
        assertNull(info.remainingDistance)
    }

    @Test fun unitsAndSeparatorsDoNotCollide() {
        assertNull(NavTextParser.distance("5 min"))
        assertNull(NavTextParser.distance("12 MB"))
        assertEquals(1609.344, NavTextParser.distance("1 mi")!!.meters, 0.001)
        assertEquals(304.8, NavTextParser.distance("1,000 ft")!!.meters, 0.001)
        assertEquals(1200.0, NavTextParser.distance("1,2 กม.")!!.meters, 0.001)
    }

    @Test fun reroutingCarriesNothingElse() {
        val info = parse("Rerouting…", "15 min · 6 km")!!
        assertTrue(info.rerouting)
        assertNull(info.nextDistance)
        assertNotNull(parse("กำลังเปลี่ยนเส้นทาง"))
    }

    @Test fun arrival() {
        assertTrue(parse("You have arrived", "Central World")!!.arrived)
        assertTrue(parse("คุณมาถึงแล้ว")!!.arrived)
    }

    @Test fun unrelatedNotificationsAreNotGuidance() {
        assertNull(parse("Downloading offline map", "12 MB of 80 MB"))
        assertNull(parse("Sharing your location", "For 1 hr"))
    }

    @Test fun googleMapsAcceptance() {
        fun nav(pkg: String = "com.google.android.apps.maps", ongoing: Boolean = true, category: String? = null, vararg t: String) =
            GoogleMapsProvider.isNavigation(NavNotification(pkg, ongoing, category, t.toList()))
        assertTrue(nav(category = "navigation", t = arrayOf("Starting")))
        assertTrue(nav(t = arrayOf("200 m", "Turn left", "3 min · 1 km")))
        assertTrue(!nav(t = arrayOf("Sharing your location", "For 1 hr")))
        assertTrue(!nav(ongoing = false, category = "navigation", t = arrayOf("200 m")))
        assertTrue(!nav(pkg = "com.example", category = "navigation", t = arrayOf("200 m")))
    }
}
