package dev.autobridge.aareceiver

/** The next manoeuvre, reduced to what a dashboard draws. */
enum class Turn {
    UNKNOWN, STRAIGHT, KEEP_LEFT, KEEP_RIGHT, SLIGHT_LEFT, SLIGHT_RIGHT, LEFT, RIGHT, SHARP_LEFT, SHARP_RIGHT,
    U_TURN_LEFT, U_TURN_RIGHT, MERGE, ROUNDABOUT, FERRY, DESTINATION
}

/** What the phone says about the route. Null fields were not sent. */
data class NavigationInfo(
    val active: Boolean = false,
    val rerouting: Boolean = false,
    val turn: Turn = Turn.UNKNOWN,
    val roundaboutExit: Int? = null,
    /** The road after the turn, or the instruction text when the phone sends no road. */
    val road: String? = null,
    val currentRoad: String? = null,
    val distanceMeters: Int? = null,
    /** The distance as the phone words it, in the driver's own units; preferred over metres. */
    val distanceText: String? = null,
    val secondsToTurn: Long? = null,
    val arrivalText: String? = null,
    val secondsToArrival: Long? = null,
)

/**
 * Folds the navigation channel's messages into a [NavigationInfo].
 *
 * Phones that agree on protocol 1.6 or later send NavigationState and CurrentPosition; older ones
 * send NextTurn and NextTurnDistance. Both are understood.
 */
object NavigationReader {
    const val STATUS = 0x8003
    const val NEXT_TURN = 0x8004
    const val NEXT_TURN_DISTANCE = 0x8005
    const val STATE = 0x8006
    const val POSITION = 0x8007

    fun apply(now: NavigationInfo, type: Int, payload: ByteArray): NavigationInfo {
        val message = ProtoMessage.parse(payload)
        return when (type) {
            STATUS -> when (message.int(1)) {
                1 -> now.copy(active = true, rerouting = false)
                3 -> now.copy(active = true, rerouting = true)
                // The route is over; its last turn must not stay on the dashboard.
                else -> NavigationInfo()
            }
            NEXT_TURN -> now.copy(
                active = true,
                turn = legacyTurn(message.int(3) ?: 0, left = message.int(2) == 1),
                road = message.string(1)?.ifBlank { null },
                roundaboutExit = message.int(5)?.takeIf { it > 0 },
            )
            NEXT_TURN_DISTANCE -> now.copy(
                active = true,
                distanceMeters = message.int(1),
                distanceText = null,
                secondsToTurn = message.long(2),
            )
            STATE -> {
                val step = message.messages(1).firstOrNull() ?: return now
                val maneuver = step.message(1)
                now.copy(
                    active = true,
                    turn = turn(maneuver?.int(1) ?: 0),
                    roundaboutExit = maneuver?.int(2)?.takeIf { it > 0 },
                    road = (step.message(2)?.string(1) ?: step.message(4)?.string(1))?.ifBlank { null },
                )
            }
            POSITION -> {
                val step = message.message(1)
                val distance = step?.message(1)
                val arrival = message.messages(2).lastOrNull()
                now.copy(
                    active = true,
                    distanceMeters = distance?.int(1),
                    distanceText = distance?.let(::words),
                    secondsToTurn = step?.long(2),
                    arrivalText = arrival?.string(2)?.ifBlank { null },
                    secondsToArrival = arrival?.long(3),
                    currentRoad = message.message(3)?.string(1)?.ifBlank { null },
                )
            }
            else -> now
        }
    }

    private fun words(distance: ProtoMessage): String? {
        val value = distance.string(2)?.ifBlank { null } ?: return null
        val unit = when (distance.int(3)) {
            1 -> "m"
            2, 3 -> "km"
            4, 5 -> "mi"
            6 -> "ft"
            7 -> "yd"
            else -> return null
        }
        return "$value $unit"
    }

    private fun turn(code: Int): Turn = when (code) {
        2, 36 -> Turn.STRAIGHT
        3, 25 -> Turn.KEEP_LEFT
        4, 26 -> Turn.KEEP_RIGHT
        5, 13, 21 -> Turn.SLIGHT_LEFT
        6, 14, 22 -> Turn.SLIGHT_RIGHT
        7, 15, 23 -> Turn.LEFT
        8, 16, 24 -> Turn.RIGHT
        9, 17 -> Turn.SHARP_LEFT
        10, 18 -> Turn.SHARP_RIGHT
        11, 19 -> Turn.U_TURN_LEFT
        12, 20 -> Turn.U_TURN_RIGHT
        27, 28, 29 -> Turn.MERGE
        in 30..35 -> Turn.ROUNDABOUT
        37, 38 -> Turn.FERRY
        in 39..42 -> Turn.DESTINATION
        else -> Turn.UNKNOWN
    }

    private fun legacyTurn(code: Int, left: Boolean): Turn = when (code) {
        2, 14 -> Turn.STRAIGHT
        3 -> if (left) Turn.SLIGHT_LEFT else Turn.SLIGHT_RIGHT
        4, 7, 8 -> if (left) Turn.LEFT else Turn.RIGHT
        5 -> if (left) Turn.SHARP_LEFT else Turn.SHARP_RIGHT
        6 -> if (left) Turn.U_TURN_LEFT else Turn.U_TURN_RIGHT
        9 -> if (left) Turn.KEEP_LEFT else Turn.KEEP_RIGHT
        10 -> Turn.MERGE
        11, 12, 13 -> Turn.ROUNDABOUT
        16, 17 -> Turn.FERRY
        19 -> Turn.DESTINATION
        else -> Turn.UNKNOWN
    }
}
