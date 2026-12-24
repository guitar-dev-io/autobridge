package dev.autobridge.duoscreen.system

/**
 * When the ADB helper tries to reach the app, and when it gives up.
 *
 * An app that runs but never takes the helper's binder is most likely a build without the provider
 * for it, such as another version installed over the one that started the helper. Each failure
 * doubles the wait, and [MAX_FAILURES] in a row, about six minutes, end the helper. A new process
 * of the app may be a new version, so it is tried at once and starts the count again.
 */
internal class DuoScreenRelayRetry {
    private var pid = 0
    private var failures = 0
    private var nextAt = 0L

    /** Whether to try the app's process [appPid] now. */
    fun shouldTry(appPid: Int, now: Long): Boolean {
        if (appPid != pid) {
            pid = appPid
            onReached()
        }
        return now >= nextAt
    }

    fun onReached() {
        failures = 0
        nextAt = 0L
    }

    /** Notes a failed try; true when the helper should end. */
    fun onFailed(now: Long): Boolean {
        failures++
        nextAt = now + (FIRST_WAIT_MS shl (failures - 1).coerceAtMost(5)).coerceAtMost(MAX_WAIT_MS)
        return failures >= MAX_FAILURES
    }

    companion object {
        const val FIRST_WAIT_MS = 2_000L
        const val MAX_WAIT_MS = 60_000L
        const val MAX_FAILURES = 11
    }
}
