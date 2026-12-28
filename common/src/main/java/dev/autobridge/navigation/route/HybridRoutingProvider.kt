package dev.autobridge.navigation.route

enum class RoutingMode { AUTO, OFFLINE_ONLY, ONLINE_ONLY }

/**
 * Chooses between the phone's own engine and the server, one request at a time.
 *
 * In [RoutingMode.AUTO] the phone answers where its road data covers the trip, and the other one
 * is asked only when the first fails. A trip under way stays with what calculated it
 * ([RouteRequest.keep]), so the two do not take turns while driving. Without road data installed,
 * AUTO is exactly the server.
 */
class HybridRoutingProvider(
    private val mode: RoutingMode,
    private val offline: OfflineRoutingProvider?,
    private val online: RoutingProvider
) : RoutingProvider {
    private companion object {
        val NO_ROADS = setOf(RoutingError.NO_OFFLINE_DATA, RoutingError.NO_ROUTE)
    }

    override val name = online.name
    override val destinationHost: String? = if (mode == RoutingMode.OFFLINE_ONLY) null else online.destinationHost

    /** Asks what calculated the route, so its own line is what is looked up, and nobody else hears of it. */
    override suspend fun speedLimits(points: List<GeoPoint>, profile: RouteProfile, source: RouteSource): IntArray? =
        if (source == RouteSource.OFFLINE) offline?.speedLimits(points, profile, source)
        else if (mode == RoutingMode.OFFLINE_ONLY) null else online.speedLimits(points, profile, source)

    override suspend fun route(request: RouteRequest): List<Route> {
        if (mode == RoutingMode.ONLINE_ONLY) return online.route(request)
        val local = offline ?: if (mode == RoutingMode.OFFLINE_ONLY) throw RoutingException(RoutingError.NO_OFFLINE_DATA) else return online.route(request)
        val coverage = local.coverage(request)
        if (mode == RoutingMode.OFFLINE_ONLY) return try {
            local.route(request)
        } catch (error: RoutingException) {
            // With a region missing on the way, "no route" says nothing about the roads.
            throw if (error.error == RoutingError.NO_ROUTE && coverage != Coverage.FULL) RoutingException(RoutingError.NO_OFFLINE_DATA) else error
        }

        if (coverage == Coverage.NONE) return try {
            online.route(request).map { it.copy(fallback = request.keep == RouteSource.OFFLINE) }
        } catch (error: RoutingException) {
            throw if (error.error == RoutingError.NETWORK) RoutingException(RoutingError.NO_OFFLINE_DATA) else error
        }

        val offlineFirst = when (request.keep) {
            RouteSource.OFFLINE -> true
            RouteSource.ONLINE -> false
            // A gap on the way could mean a long detour round it, which a server would not make.
            null -> coverage == Coverage.FULL
        }
        val first: RoutingProvider = if (offlineFirst) local else online
        val second: RoutingProvider = if (offlineFirst) online else local
        return try {
            first.route(request)
        } catch (error: RoutingException) {
            // No server chosen: the phone's own reason is the one worth showing.
            if (second.destinationHost == null && second !== local) throw error
            try {
                second.route(request).map { it.copy(fallback = true) }
            } catch (other: RoutingException) {
                throw when {
                    offlineFirst && other.error == RoutingError.NETWORK -> error
                    // The server did answer, and what it said matters more than a missing region.
                    !offlineFirst && error.error != RoutingError.NETWORK && other.error in NO_ROADS -> error
                    else -> other
                }
            }
        }
    }
}
