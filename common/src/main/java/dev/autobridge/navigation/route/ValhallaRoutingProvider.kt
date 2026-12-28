package dev.autobridge.navigation.route

import java.io.IOException
import java.net.URI

/** A Valhalla server's `/route`. */
class ValhallaRoutingProvider(private val endpoint: String, private val http: HttpClient) : RoutingProvider {
    override val name = "Valhalla"
    override val destinationHost: String? = hostOf(endpoint)

    override suspend fun route(request: RouteRequest): List<Route> {
        if (destinationHost == null) throw RoutingException(RoutingError.NOT_CONFIGURED)
        val (status, body) = try {
            http.send(endpoint.trimEnd('/') + "/route", ValhallaJson.request(request))
        } catch (error: IOException) {
            throw RoutingException(RoutingError.NETWORK, error.message)
        }
        return when {
            status == 200 -> ValhallaJson.routes(body)
            status == 429 -> throw RoutingException(RoutingError.RATE_LIMITED)
            status == 400 -> throw RoutingException(RoutingError.NO_ROUTE)
            else -> throw RoutingException(RoutingError.SERVER, "HTTP $status")
        }
    }

    override suspend fun limits(route: Route, profile: RouteProfile): SpeedLimits? {
        if (destinationHost == null || route.distanceM > SpeedLimits.LONGEST_M) return null
        val (status, body) = try {
            http.send(endpoint.trimEnd('/') + "/trace_attributes", SpeedLimits.request(route, profile))
        } catch (error: IOException) {
            return null
        }
        return if (status == 200) SpeedLimits.parse(body, route) else null
    }

    companion object {
        /** The host of a usable endpoint, or null. Plain HTTP is only for a server on the LAN. */
        fun hostOf(endpoint: String): String? {
            val uri = runCatching { URI(endpoint.trim()) }.getOrNull() ?: return null
            val host = uri.host ?: return null
            return when (uri.scheme?.lowercase()) {
                "https" -> host
                "http" -> host.takeIf { isLocal(it) }
                else -> null
            }
        }

        private fun isLocal(host: String) = host == "localhost" || host.startsWith("127.") ||
            host.startsWith("10.") || host.startsWith("192.168.") ||
            Regex("172\\.(1[6-9]|2[0-9]|3[01])\\..*").matches(host)
    }
}
