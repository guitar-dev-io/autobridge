package dev.autobridge.mycar

import android.content.Context
import android.os.SystemClock
import dev.autobridge.R
import dev.autobridge.car.HomeVehicleLine
import dev.autobridge.core.state.RecentActivityStore
import dev.autobridge.maintenance.MaintenanceStats
import dev.autobridge.maintenance.MaintenanceStore
import dev.autobridge.maintenance.MaintenanceText
import dev.autobridge.obd.Zone
import dev.autobridge.parking.ParkingStore

/**
 * The one line Home's My Car card says about the car, out of what the car tools already know.
 *
 * Something to act on comes first, then what the car reports now, then where it is parked, then the
 * next service. With none of them the card keeps its plain description; nothing is made up.
 */
data class MyCarLine(val text: String, val tone: MyCarFacts.Tone = MyCarFacts.Tone.NORMAL) {

    /** What the stores say. They change on other pages, so once per visit to Home is enough. */
    data class Stored(val service: MyCarLine?, val parking: MyCarLine?)

    companion object {
        /** A spot older than this was never cleared rather than still where the car is. */
        const val PARKING_MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000

        fun choose(stored: Stored, live: MyCarLine?): MyCarLine? {
            val due = stored.service?.takeIf { it.tone == MyCarFacts.Tone.ALERT || it.tone == MyCarFacts.Tone.WARN }
            return live?.takeIf { it.tone == MyCarFacts.Tone.ALERT } ?: due ?: live ?: stored.parking ?: stored.service
        }

        fun parkingIsCurrent(savedMs: Long, nowMs: Long): Boolean = nowMs - savedMs <= PARKING_MAX_AGE_MS

        fun stored(context: Context, nowMs: Long = System.currentTimeMillis()): Stored {
            val headline = MyCarFacts.maintenanceHeadline(
                MaintenanceStats.ordered(
                    MaintenanceStore.all(context), MaintenanceStore.currentOdometer(context), nowMs,
                    kmPerDay = MaintenanceStore.kmPerDay(context)
                )
            )
            // An item with nothing to measure against has no standing worth a place on Home.
            val service = headline?.takeIf { it.kmLeft != null || it.daysLeft != null }?.let {
                MyCarLine("${it.item.name} · ${MaintenanceText.standing(context, it)}", MyCarFacts.maintenanceTone(it))
            }
            val parking = ParkingStore.get(context)?.takeIf { parkingIsCurrent(it.savedMs, nowMs) }?.let { spot ->
                val age = context.getString(R.string.home_my_car_parked, RecentActivityStore.relativeAge(context, spot.savedMs, nowMs))
                MyCarLine(listOf(age, spot.note).filter { it.isNotBlank() }.joinToString(" · "))
            }
            return Stored(service, parking)
        }

        /** Two readings from the OBD adapter while it is answering, a dangerous one first; else null. */
        fun live(context: Context): MyCarLine? {
            val line = HomeVehicleLine.read(context, SystemClock.elapsedRealtime())
            val shown = line.readings.sortedByDescending { it.zone == Zone.DANGER }.take(2)
            if (shown.isEmpty()) return null
            val text = shown.joinToString(" · ") { "${it.name} ${it.value} ${it.unit}".trim() }
            return MyCarLine(
                if (line.demo) context.getString(R.string.obd_demo_badge) + " · " + text else text,
                if (shown.first().zone == Zone.DANGER) MyCarFacts.Tone.ALERT else MyCarFacts.Tone.NORMAL
            )
        }
    }
}
