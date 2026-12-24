package dev.autobridge.poc.wayondroid

/**
 * Holds [count] idle `sleep` children, standing in for a guest's process tree.
 *
 * They cost almost nothing, so an ending is about their number, not about memory or CPU.
 */
class ChildProcessProbe(private val count: Int, private val command: List<String> = listOf("/system/bin/sleep", "3600")) {
    private companion object {
        /** Java's exit value for a child ended by SIGKILL is 128 + 9. */
        const val EXIT_SIGKILL = 137
    }

    private val children = mutableListOf<Process>()

    /** Starts the children. If one cannot be started the rest are cleaned up and the error is thrown. */
    @Synchronized
    fun start() {
        check(children.isEmpty()) { "Already started" }
        try {
            repeat(count) { children += ProcessBuilder(command).start() }
        } catch (error: Exception) {
            stop()
            throw error
        }
    }

    @Synchronized
    fun census(seconds: Int): ProbeResult = ProbeResult(
        started = children.size,
        alive = children.count { it.isAlive },
        killedBySignal9 = children.count { !it.isAlive && it.exitValue() == EXIT_SIGKILL },
        seconds = seconds,
    )

    @Synchronized
    fun stop() {
        children.forEach { it.destroyForcibly() }
        children.clear()
    }
}
