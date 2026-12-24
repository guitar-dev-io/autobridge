package dev.autobridge.boxmode.session

/** Why a session ended, and so whether connecting again could go any differently. */
sealed interface EndReason {
    val retryable: Boolean get() = false

    data object Stopped : EndReason
    data object HeadUnitSaidBye : EndReason

    /**
     * The head unit does not accept this phone's certificate. Final for that unit: Box Mode never
     * tries another identity.
     */
    data class AuthRefused(val status: Int?) : EndReason

    /** The user has not approved this head unit; [fingerprint] is null when it showed no certificate. */
    data class HeadUnitNotTrusted(val fingerprint: String?) : EndReason
    data class Unsupported(val what: String) : EndReason
    data class LinkLost(val detail: String) : EndReason { override val retryable get() = true }
}

/** Waits 1, 2, 4, 8, 16 s between attempts, then gives up. A session that worked starts over. */
class ReconnectPolicy(private val maxAttempts: Int = 5) {
    private var attempts = 0

    fun onConnected() { attempts = 0 }

    /** How long to wait before the next attempt, or null to stop. */
    fun nextDelayMs(reason: EndReason): Long? {
        if (!reason.retryable || attempts >= maxAttempts) return null
        return 1000L shl attempts++
    }
}
