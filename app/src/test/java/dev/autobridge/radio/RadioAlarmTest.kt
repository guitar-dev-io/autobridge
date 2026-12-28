package dev.autobridge.radio

import dev.autobridge.car.CarStationTile
import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Test

class RadioAlarmTest {
    private val zone = TimeZone.getTimeZone("Asia/Bangkok")

    private fun at(day: Int, hour: Int, minute: Int, second: Int = 0): Long =
        Calendar.getInstance(zone).apply {
            clear()
            set(2026, Calendar.DECEMBER, day, hour, minute, second)
        }.timeInMillis

    @Test
    fun laterTodayIsToday() {
        assertEquals(at(28, 7, 0), RadioAlarm.nextTrigger(at(28, 6, 59, 30), 7, 0, zone))
    }

    @Test
    fun aTimeAlreadyPassedOrJustReachedIsTomorrow() {
        assertEquals(at(29, 7, 0), RadioAlarm.nextTrigger(at(28, 7, 0), 7, 0, zone))
        assertEquals(at(29, 7, 0), RadioAlarm.nextTrigger(at(28, 23, 10), 7, 0, zone))
    }

    @Test
    fun aThaiTileShowsItsConsonantNotTheVowelBeforeIt() {
        assertEquals("ส", CarStationTile.label("เสียงอีสาน"))
        assertEquals("พ", CarStationTile.label("เพื่อนคนเดินทาง"))
        assertEquals("ล", CarStationTile.label("ลูกทุ่ง"))
    }
}
