package dev.autobridge.duoscreen.system

/**
 * The pairing dialogs one search has found and not tried yet. A closed dialog can still be announced
 * for a while next to the open one, so the newest goes first and none is offered twice.
 */
internal class AdbPairingEndpoints {
    data class Endpoint(val host: String?, val port: Int)

    private val waiting = ArrayDeque<Endpoint>()
    private val seen = mutableSetOf<Endpoint>()

    @Synchronized
    fun add(host: String?, port: Int) {
        val endpoint = Endpoint(host, port)
        if (seen.add(endpoint)) waiting.addLast(endpoint)
    }

    @Synchronized
    fun takeNewest(): Endpoint? = waiting.removeLastOrNull()
}
