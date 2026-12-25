package dev.autobridge.projection.cluster

/** A typed address. Pure, so what is accepted is a unit test. */
data class ClusterEndpoint(val host: String, val port: Int) {
    companion object {
        fun parse(text: String): ClusterEndpoint? {
            val typed = text.trim()
            if (typed.isEmpty() || typed.any { it.isWhitespace() || it == '/' }) return null
            // More than one colon is a bare IPv6 address, unless it is written [address]:port.
            val bracket = Regex("""\[([0-9A-Fa-f:.%a-z]+)](?::(\d+))?""").matchEntire(typed)
            val (host, port) = when {
                bracket != null -> bracket.groupValues[1] to bracket.groupValues[2]
                typed.count { it == ':' } == 1 -> typed.substringBefore(':') to typed.substringAfter(':').ifEmpty { "x" }
                else -> typed to ""
            }
            if (host.isEmpty()) return null
            val number = if (port.isEmpty()) ClusterStore.HEAD_UNIT_PORT else port.toIntOrNull() ?: return null
            return if (number in 1..65535) ClusterEndpoint(host, number) else null
        }
    }
}
