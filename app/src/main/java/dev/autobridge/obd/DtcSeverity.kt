package dev.autobridge.obd

import android.content.Context
import dev.autobridge.R
import dev.autobridge.ui.AutoBridgeDesign

/**
 * How a trouble code is marked on every screen: one symbol, one colour and one line of advice for
 * each level, most serious first. The symbol says the same as the colour, for eyes that cannot
 * tell the colours apart.
 */
enum class DtcSeverity(val symbol: String, val color: Int, val title: Int, val advice: Int) {
    RED("!!", ZoneColors.DANGER, R.string.obd_dtc_level_red, R.string.obd_dtc_urgency_high),
    AMBER("!", ZoneColors.CAUTION, R.string.obd_dtc_level_amber, R.string.obd_dtc_urgency_medium),
    BLUE("i", ZoneColors.COLD, R.string.obd_dtc_level_blue, R.string.obd_dtc_urgency_low),
    UNKNOWN("?", AutoBridgeDesign.TEXT_MUTED, R.string.obd_dtc_level_unknown, R.string.obd_dtc_urgency_unknown);

    companion object {
        fun of(info: DtcInfo?): DtcSeverity = when (info?.urgency) {
            DtcUrgency.HIGH -> RED
            DtcUrgency.MEDIUM -> AMBER
            DtcUrgency.LOW -> BLUE
            null -> UNKNOWN
        }

        fun of(context: Context, code: String, car: Vehicle?): DtcSeverity = of(DtcDatabase.lookup(context, code, car))
    }
}
