package dev.autobridge.navigation.route

import dev.autobridge.navigation.Maneuver
import dev.autobridge.navigation.NavDistance
import dev.autobridge.navigation.NavInfo
import dev.autobridge.navigation.NavProviderId
import dev.autobridge.navigation.NavState
import dev.autobridge.navigation.NavStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class SessionPhase { IDLE, ROUTING, PREVIEW, ACTIVE, ARRIVED }

/** [until] is when the position has to be forgotten, in epoch milliseconds: Google allows its own to be kept thirty days. */
data class Destination(val point: GeoPoint, val label: String, val until: Long? = null)

data class SessionState(
    val phase: SessionPhase = SessionPhase.IDLE,
    val destination: Destination? = null,
    val waypoints: List<Destination> = emptyList(),
    /** The choices while [SessionPhase.PREVIEW]; the followed route alone once [SessionPhase.ACTIVE]. */
    val routes: List<Route> = emptyList(),
    val selected: Int = 0,
    val progress: RouteProgress? = null,
    val rerouting: Boolean = false,
    val gpsLost: Boolean = false,
    val error: RoutingError? = null
) {
    val route: Route? get() = routes.getOrNull(selected)

    /** The stops not yet driven past. */
    val remainingWaypoints: List<Destination>
        get() {
            val followed = route ?: return waypoints
            val traveled = progress?.traveledM ?: 0.0
            val arrivals = followed.maneuvers.filter { it.isArrival }.map { followed.cumulativeM[it.beginIndex] }
            return waypoints.drop(arrivals.dropLast(1).count { it <= traveled + RouteProgressTracker.ARRIVE_M })
        }

    /** True while this session, not another app's notification, is what guides. */
    val guiding: Boolean get() = phase == SessionPhase.ACTIVE || phase == SessionPhase.ARRIVED
}

/** The words for guidance, in the UI language. */
interface NavTexts {
    fun instruction(maneuver: RouteManeuver): String
    /** Where the turn leads: what its sign says, or else the road's name. */
    fun road(maneuver: RouteManeuver): String? = maneuver.street
    /** The side and number of an exit; null for any other turn without a number. */
    fun exitLabel(maneuver: RouteManeuver): String? = null
    fun distance(meters: Double): String
    fun duration(seconds: Double): String
    fun arrivalTime(secondsFromNow: Double): String
}

/** Options that may change between requests. */
data class RouteOptions(val avoidTolls: Boolean = false, val avoidHighways: Boolean = false, val autoReroute: Boolean = true,
    val profile: RouteProfile = RouteProfile.CAR, val speedLimits: Boolean = false)

/**
 * The one native navigation session: every surface reads [state] and [guidance]. Call it from the
 * [scope]'s dispatcher only (the main thread in the app).
 */
class NavigationSession(
    private val scope: CoroutineScope,
    private val provider: () -> RoutingProvider,
    private val texts: NavTexts,
    private val options: () -> RouteOptions,
    private val clock: () -> Long,
    /** Puts a reroute's start on the road being driven; null leaves the raw position. */
    private val matcher: () -> RoadMatcher? = { null }
) {
    private val _state = MutableStateFlow(SessionState())
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val _guidance = MutableStateFlow<NavState?>(null)

    /** The same guidance in the widgets' terms; null while this session is not guiding. */
    val guidance: StateFlow<NavState?> = _guidance.asStateFlow()

    private var tracker: RouteProgressTracker? = null
    private val reroute = RerouteManager()
    private var request: Job? = null
    private var limits: SpeedLimits? = null
    private var limitsRequest: Job? = null
    private var limitsRetryMs = 0L
    private var limitsFailures = 0
    private var lastFixMs: Long? = null
    private var lastFix: LocationFix? = null
    private val trace = ArrayDeque<LocationFix>()

    /** Calculates routes and waits in preview; [start] begins guidance. */
    fun plan(origin: GeoPoint, destination: Destination, waypoints: List<Destination> = emptyList()) {
        stop()
        set(SessionState(SessionPhase.ROUTING, destination, waypoints))
        request = scope.launch {
            val chosen = options()
            try {
                val routes = provider().route(
                    RouteRequest(origin, destination.point, waypoints.map { it.point },
                        chosen.avoidTolls, chosen.avoidHighways, alternatives = 2, profile = chosen.profile)
                )
                if (routes.isEmpty()) throw RoutingException(RoutingError.NO_ROUTE)
                set(_state.value.copy(phase = SessionPhase.PREVIEW, routes = routes, selected = 0))
            } catch (error: CancellationException) {
                throw error
            } catch (error: RoutingException) {
                set(_state.value.copy(phase = SessionPhase.IDLE, error = error.error))
            } catch (error: Exception) {
                set(_state.value.copy(phase = SessionPhase.IDLE, error = RoutingError.NETWORK))
            }
        }
    }

    fun select(index: Int) {
        val now = _state.value
        if (now.phase == SessionPhase.PREVIEW && index in now.routes.indices) set(now.copy(selected = index))
    }

    fun start() {
        val now = _state.value
        val route = now.route ?: return
        if (now.phase != SessionPhase.PREVIEW) return
        tracker = RouteProgressTracker(route)
        reroute.reset()
        lastFixMs = clock()
        set(now.copy(phase = SessionPhase.ACTIVE, routes = listOf(route), selected = 0, progress = null))
        lastFix?.let { onLocation(it.copy(timeMs = clock())) }
    }

    /** Ends or cancels everything, including a request in flight. */
    fun stop() {
        request?.cancel()
        request = null
        tracker = null
        forgetLimits()
        lastFixMs = null
        trace.clear()
        set(SessionState())
    }

    fun onLocation(fix: LocationFix) {
        lastFix = fix
        val now = _state.value
        if (now.phase != SessionPhase.ACTIVE) return
        val progress = tracker?.update(fix) ?: return
        lastFixMs = fix.timeMs
        trace.addLast(fix)
        if (trace.size > TRACE_FIXES) trace.removeFirst()
        if (progress.arrived) {
            request?.cancel()
            set(now.copy(phase = SessionPhase.ARRIVED, progress = progress, rerouting = false, gpsLost = false))
            return
        }
        // Back on the old line cancels the need for a new one.
        val stillRerouting = now.rerouting && progress.offRoute
        if (now.rerouting && !progress.offRoute) request?.cancel()
        set(now.copy(progress = progress, gpsLost = false, rerouting = stillRerouting,
            error = if (progress.offRoute) now.error else null))
        now.route?.takeIf { !progress.offRoute && options().speedLimits }?.let { askLimits(it, progress.segment) }
        if (progress.offRoute && !fix.estimated && options().autoReroute && request?.isActive != true && reroute.mayRequest(fix.timeMs, now.route?.source == RouteSource.OFFLINE)) {
            recalculate(fix)
        }
    }

    /** Keeps the posted limits known a good way ahead, one stretch at a time. */
    private fun askLimits(route: Route, segment: Int) {
        val known = limits?.takeIf { it.route === route } ?: run {
            forgetLimits()
            SpeedLimits.none(route).also { limits = it }
        }
        val from = known.knownUntil
        if (from >= route.points.size - 1 || limitsRequest?.isActive == true) return
        if (from > 0 && route.cumulativeM[from] - route.cumulativeM[segment] > LIMITS_AHEAD_M) return
        if (limitsFailures >= LIMITS_TRIES || clock() < limitsRetryMs) return
        limitsRequest = scope.launch {
            val stretch = route.points.subList(from, SpeedLimits.stretchEnd(route, from) + 1)
            val found = try {
                provider().speedLimits(stretch, options().profile, route.source)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                null
            }
            if (limits !== known) return@launch
            if (found == null) {
                // Guidance does without; a few more tries, then no more for this route.
                limitsFailures++
                limitsRetryMs = clock() + LIMITS_RETRY_MS
            } else {
                limitsFailures = 0
                limits = known.plus(found)
                set(_state.value)
            }
        }
    }

    private fun forgetLimits() {
        limitsRequest?.cancel()
        limitsRequest = null
        limits = null
        limitsRetryMs = 0L
        limitsFailures = 0
    }

    /** Drops guidance that has not been confirmed by a position for too long. */
    fun tick() {
        val now = _state.value
        val last = lastFixMs ?: return
        if (now.phase == SessionPhase.ACTIVE && !now.gpsLost && clock() - last >= GPS_LOST_MS) set(now.copy(gpsLost = true))
    }

    private fun recalculate(fix: LocationFix) {
        val now = _state.value
        val destination = now.destination ?: return
        val route = now.route ?: return
        // Stops already driven past are not asked for again.
        val remaining = now.remainingWaypoints
        val chosen = options()
        reroute.onRequest(fix.timeMs)
        set(now.copy(rerouting = true, error = null))
        request = scope.launch {
            try {
                val from = matcher()?.match(trace.toList(), chosen.profile) ?: fix
                val routes = provider().route(
                    RouteRequest(from.point, destination.point, remaining.map { it.point }, chosen.avoidTolls,
                        chosen.avoidHighways, headingDeg = fix.bearingDeg?.toInt(), profile = chosen.profile, keep = route.source)
                )
                val next = routes.firstOrNull() ?: throw RoutingException(RoutingError.NO_ROUTE)
                reroute.onSuccess()
                tracker = RouteProgressTracker(next)
                set(_state.value.copy(routes = listOf(next), selected = 0, waypoints = remaining,
                    progress = null, rerouting = false, error = null))
                lastFix?.let { onLocation(it) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                reroute.onFailure()
                set(_state.value.copy(rerouting = false, error = (error as? RoutingException)?.error ?: RoutingError.NETWORK))
            }
        }
    }

    private fun set(next: SessionState) {
        _state.value = next
        val shown = guidanceFor(next)
        if (shown?.status != _guidance.value?.status || shown?.info != _guidance.value?.info) _guidance.value = shown
    }

    private fun guidanceFor(state: SessionState): NavState? {
        if (!state.guiding) return null
        val at = clock()
        if (state.phase == SessionPhase.ARRIVED) {
            return NavState(NavStatus.ARRIVED, NavInfo(NavProviderId.VALHALLA, maneuver = Maneuver.DESTINATION, arrived = true), at)
        }
        if (state.gpsLost) return NavState(NavStatus.NO_GPS, null, at)
        if (state.rerouting) return NavState(NavStatus.REROUTING, NavInfo(NavProviderId.VALHALLA, rerouting = true), at)
        val progress = state.progress ?: return NavState(NavStatus.WAITING, null, at)
        // Off the route with no new one yet: the old turns would be wrong.
        if (progress.offRoute) return NavState(NavStatus.WAITING, null, at)
        val next = progress.next
        val toNext = rounded(progress.distanceToNextM)
        val remaining = rounded(progress.remainingM)
        val info = NavInfo(
            provider = NavProviderId.VALHALLA,
            instruction = next?.let { texts.instruction(it) },
            maneuver = next?.kind,
            nextDistance = NavDistance(toNext, texts.distance(toNext)),
            roadName = next?.let { texts.road(it) },
            exitLabel = next?.let { texts.exitLabel(it) },
            remainingDistance = NavDistance(remaining, texts.distance(remaining)),
            remainingDurationSec = progress.remainingSec.toLong(),
            remainingDurationText = texts.duration(progress.remainingSec),
            etaText = texts.arrivalTime(progress.remainingSec),
            roundaboutExit = next?.roundaboutExit,
            lanes = next?.lanes?.takeIf { MapCamera.showsLanes(progress, lastFix?.speedMps ?: 0f) }.orEmpty(),
            speedLimitKmh = limits?.takeIf { it.route === state.route }?.at(progress.segment)
        )
        return NavState(NavStatus.ACTIVE, info, at)
    }

    companion object {
        const val GPS_LOST_MS = 10_000L
        private const val TRACE_FIXES = 10
        private const val LIMITS_AHEAD_M = 5_000.0
        private const val LIMITS_RETRY_MS = 30_000L
        private const val LIMITS_TRIES = 3

        /** Steps a driver reads calmly, and fewer redraws: 10 m near, coarser far away. */
        fun rounded(meters: Double): Double {
            val step = when {
                meters < 200 -> 10.0
                meters < 1000 -> 50.0
                meters < 10_000 -> 100.0
                else -> 1000.0
            }
            return Math.round(meters / step) * step
        }
    }
}
