package dev.autobridge.car

import android.util.Log
import android.graphics.Color
import androidx.car.app.CarContext
import androidx.car.app.model.CarIcon
import androidx.car.app.model.DateTimeWithZone
import androidx.car.app.model.Distance
import androidx.car.app.navigation.NavigationManager
import androidx.car.app.navigation.NavigationManagerCallback
import androidx.car.app.navigation.model.Destination
import androidx.car.app.navigation.model.Step
import androidx.car.app.navigation.model.TravelEstimate
import androidx.car.app.navigation.model.Trip
import androidx.core.graphics.drawable.IconCompat
import dev.autobridge.navigation.ManeuverIcon
import dev.autobridge.navigation.route.LocationFeed
import dev.autobridge.navigation.route.NativeNavigation
import dev.autobridge.navigation.route.NativeTexts
import dev.autobridge.navigation.route.NavigationSession
import dev.autobridge.navigation.route.RouteManeuver
import dev.autobridge.navigation.route.SessionPhase
import dev.autobridge.navigation.route.SessionState
import dev.autobridge.speed.CarSpeedSource
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.TimeZone
import androidx.car.app.navigation.model.Maneuver as CarManeuver
import dev.autobridge.navigation.Maneuver

/**
 * Tells Android Auto about this app's own trip for as long as the car is connected, whichever
 * screen is up: that it is navigating (so another navigation app steps aside), and the next turn
 * for the instrument cluster and heads-up display.
 */
internal class CarNavigationLink(private val carContext: CarContext) {
    private val scope = MainScope()
    private var manager: NavigationManager? = null
    private var announced = false
    private val texts = NativeTexts(carContext)

    fun start() {
        // The car's own speed carries the position through tunnels; read only while something follows it.
        scope.launch {
            var source: CarSpeedSource? = null
            try {
                LocationFeed.held.collect { held ->
                    source?.stop()
                    source = if (!held) null else CarSpeedSource(carContext).also { car ->
                        car.start { if (it.valid) LocationFeed.onCarSpeed(it.kmh / 3.6f) }
                    }
                }
            } finally {
                source?.stop()
            }
        }
        val navigation = runCatching { carContext.getCarService(NavigationManager::class.java) }.getOrNull() ?: return
        manager = navigation
        runCatching {
            navigation.setNavigationManagerCallback(object : NavigationManagerCallback {
                override fun onStopNavigation() {
                    announced = false
                    NativeNavigation.stop()
                }

                override fun onAutoDriveEnabled() = NativeNavigation.setAutoDrive(true)
            })
        }.onFailure { Log.w(TAG, "no navigation callback", it) }
        scope.launch {
            // The host takes at most about one update a second; the latest state wins.
            NativeNavigation.session.state.collectLatest {
                publish(it)
                delay(UPDATE_MS)
            }
        }
    }

    fun stop() {
        scope.cancel()
        end()
        runCatching { manager?.clearNavigationManagerCallback() }
        manager = null
        NativeNavigation.setAutoDrive(false)
    }

    private fun publish(state: SessionState) {
        val navigation = manager ?: return
        if (state.phase != SessionPhase.ACTIVE) return end()
        runCatching {
            if (!announced) {
                navigation.navigationStarted()
                announced = true
            }
            navigation.updateTrip(trip(state))
        }.onFailure { Log.w(TAG, "cannot update the car", it) }
    }

    private fun end() {
        if (!announced) return
        announced = false
        runCatching { manager?.navigationEnded() }
    }

    internal fun trip(state: SessionState): Trip {
        val builder = Trip.Builder()
        val progress = state.progress
        val next = progress?.next
        // With nothing confirmed by a position, the car is told it is loading, not an old turn.
        if (progress == null || next == null || progress.offRoute || state.rerouting || state.gpsLost) {
            return builder.setLoading(true).build()
        }
        val toNextSec = if (progress.remainingM > 0) {
            progress.remainingSec * progress.distanceToNextM / progress.remainingM
        } else 0.0
        val step = Step.Builder(texts.instruction(next)).setManeuver(carManeuver(next, state))
        texts.road(next)?.let { step.setRoad(it) }
        builder.addStep(step.build(), estimate(progress.distanceToNextM, toNextSec))
        state.destination?.let {
            builder.addDestination(
                Destination.Builder().setName(it.label.ifBlank { "-" }).build(),
                estimate(progress.remainingM, progress.remainingSec)
            )
        }
        return builder.setLoading(false).build()
    }

    private fun estimate(meters: Double, seconds: Double): TravelEstimate {
        val rounded = NavigationSession.rounded(meters)
        val distance = if (rounded < 1000) Distance.create(rounded, Distance.UNIT_METERS)
        else Distance.create(rounded / 1000, Distance.UNIT_KILOMETERS_P1)
        val arrival = DateTimeWithZone.create(System.currentTimeMillis() + (seconds * 1000).toLong(), TimeZone.getDefault())
        return TravelEstimate.Builder(distance, arrival).setRemainingTimeSeconds(seconds.toLong()).build()
    }

    private fun carManeuver(next: RouteManeuver, state: SessionState): CarManeuver {
        val exit = next.roundaboutExit
        // Traffic goes round clockwise where it keeps left; Thailand is the case this app knows.
        val leftHand = state.destination?.point?.let { it.lat in 5.6..20.5 && it.lon in 97.3..105.7 } == true
        val type = when (next.kind) {
            Maneuver.STRAIGHT -> CarManeuver.TYPE_STRAIGHT
            Maneuver.TURN_LEFT -> CarManeuver.TYPE_TURN_NORMAL_LEFT
            Maneuver.TURN_RIGHT -> CarManeuver.TYPE_TURN_NORMAL_RIGHT
            Maneuver.SLIGHT_LEFT -> CarManeuver.TYPE_TURN_SLIGHT_LEFT
            Maneuver.SLIGHT_RIGHT -> CarManeuver.TYPE_TURN_SLIGHT_RIGHT
            Maneuver.SHARP_LEFT -> CarManeuver.TYPE_TURN_SHARP_LEFT
            Maneuver.SHARP_RIGHT -> CarManeuver.TYPE_TURN_SHARP_RIGHT
            Maneuver.KEEP_LEFT -> CarManeuver.TYPE_KEEP_LEFT
            Maneuver.KEEP_RIGHT -> CarManeuver.TYPE_KEEP_RIGHT
            Maneuver.UTURN -> if (leftHand) CarManeuver.TYPE_U_TURN_RIGHT else CarManeuver.TYPE_U_TURN_LEFT
            Maneuver.UTURN_LEFT -> CarManeuver.TYPE_U_TURN_LEFT
            Maneuver.UTURN_RIGHT -> CarManeuver.TYPE_U_TURN_RIGHT
            Maneuver.EXIT_LEFT -> CarManeuver.TYPE_OFF_RAMP_NORMAL_LEFT
            Maneuver.EXIT_RIGHT -> CarManeuver.TYPE_OFF_RAMP_NORMAL_RIGHT
            Maneuver.ROUNDABOUT -> when {
                exit == null || exit < 1 -> CarManeuver.TYPE_UNKNOWN
                leftHand -> CarManeuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CW
                else -> CarManeuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW
            }
            // The side of a merge, or of an exit read from words, is not known here.
            Maneuver.EXIT, Maneuver.MERGE -> CarManeuver.TYPE_UNKNOWN
            Maneuver.DESTINATION -> CarManeuver.TYPE_DESTINATION
        }
        val maneuver = CarManeuver.Builder(type)
            // The host draws what it is given: without an icon the cluster shows no arrow.
            .setIcon(CarIcon.Builder(IconCompat.createWithBitmap(ManeuverIcon.bitmap(next.kind, ICON_PX, Color.WHITE))).build())
        if (type == CarManeuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CW || type == CarManeuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW) {
            maneuver.setRoundaboutExitNumber(exit!!)
        }
        return maneuver.build()
    }

    private companion object {
        const val TAG = "AutoBridgeRoute"
        const val UPDATE_MS = 1_000L
        const val ICON_PX = 128
    }
}
