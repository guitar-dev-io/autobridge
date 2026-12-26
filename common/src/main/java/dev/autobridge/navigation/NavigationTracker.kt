package dev.autobridge.navigation

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The one navigation session: every surface collects [state], nothing else holds guidance.
 *
 * Times are passed in (elapsed-realtime milliseconds) so the expiry rules run on the JVM.
 * [state] only emits when what a surface would draw changes; a repeated notification just pushes
 * the expiry back.
 */
class NavigationTracker(private val onChange: () -> Unit = {}) {
    private val _state = MutableStateFlow(NavState(NavStatus.WAITING))
    val state: StateFlow<NavState> = _state.asStateFlow()

    private var permission = true
    private var installed = true
    private var connected = false
    private var everConnected = false

    /** The notification that owns the session; only its removal ends it. */
    private var sessionKey: String? = null
    private var info: NavInfo? = null
    private var lastSeenMs = 0L
    private var endedAtMs: Long? = null
    private var stale = false

    @Synchronized
    fun onAccess(permissionGranted: Boolean, providerInstalled: Boolean, now: Long) {
        permission = permissionGranted
        installed = providerInstalled
        if (!permission) { connected = false; clearSession() }
        publish(now)
    }

    @Synchronized
    fun onConnected(now: Long) {
        connected = true
        everConnected = true
        permission = true
        publish(now)
    }

    /** The listener is gone, so nothing on screen can be kept up to date. */
    @Synchronized
    fun onDisconnected(now: Long) {
        connected = false
        clearSession()
        publish(now)
    }

    /** A navigation notification was posted or updated; [parsed] is null when unreadable. */
    @Synchronized
    fun onNotification(key: String, parsed: NavInfo?, now: Long) {
        sessionKey = key
        info = parsed
        lastSeenMs = now
        endedAtMs = null
        stale = false
        publish(now)
    }

    @Synchronized
    fun onRemoved(key: String, now: Long) {
        if (key != sessionKey) return
        clearSession()
        endedAtMs = now
        publish(now)
    }

    /** Applies whatever the clock has made due. */
    @Synchronized
    fun tick(now: Long) {
        if (sessionKey != null && !stale && now - lastSeenMs >= STALE_AFTER_MS) {
            stale = true
            info = null
        }
        endedAtMs?.let { if (now - it >= ENDED_FOR_MS) endedAtMs = null }
        publish(now)
    }

    /** When [tick] next has something to do, or null. */
    @Synchronized
    fun nextDeadlineMs(): Long? = when {
        sessionKey != null && !stale -> lastSeenMs + STALE_AFTER_MS
        else -> endedAtMs?.plus(ENDED_FOR_MS)
    }

    @Synchronized
    fun reset(now: Long) {
        clearSession()
        publish(now)
    }

    private fun clearSession() {
        sessionKey = null
        info = null
        stale = false
        endedAtMs = null
    }

    private fun publish(now: Long) {
        val current = info
        val status = when {
            !permission -> NavStatus.PERMISSION_REQUIRED
            !installed -> NavStatus.PROVIDER_UNAVAILABLE
            !connected -> if (everConnected) NavStatus.PROVIDER_UNAVAILABLE else NavStatus.WAITING
            stale -> NavStatus.STALE
            current != null && current.arrived -> NavStatus.ARRIVED
            current != null && current.rerouting -> NavStatus.REROUTING
            current != null -> NavStatus.ACTIVE
            sessionKey != null -> NavStatus.WAITING
            endedAtMs != null -> NavStatus.ENDED
            else -> NavStatus.NO_NAVIGATION
        }
        val shown = current.takeIf { status == NavStatus.ACTIVE || status == NavStatus.REROUTING || status == NavStatus.ARRIVED }
        val old = _state.value
        if (old.status != status || old.info != shown) {
            _state.value = NavState(status, shown, now)
            onChange()
        }
    }

    companion object {
        /** Maps reposts as the distance counts down; this long without a word is not to be trusted. */
        const val STALE_AFTER_MS = 120_000L
        const val ENDED_FOR_MS = 10_000L
    }
}

/**
 * What the widgets draw. One source guides at a time: while the app's own navigation is running,
 * its guidance replaces whatever another app's notification says, and the two are never mixed.
 */
object Navigation {
    private val merged = MutableStateFlow(NavState(NavStatus.WAITING))
    private var native: NavState? = null
    val tracker = NavigationTracker { refresh() }
    val state: StateFlow<NavState> = merged.asStateFlow()

    /** True while the app's own navigation is the source. */
    val nativeActive: Boolean get() = native != null

    /** Null hands the widgets back to the notification source. */
    @Synchronized
    fun setNative(next: NavState?) {
        native = next
        refresh()
    }

    /** Whether guidance widgets may appear: the widget's own flag, or a trip this app is guiding. */
    fun widgetsOn(config: NavConfig): Boolean = config.enabled || nativeActive

    @Synchronized
    private fun refresh() {
        merged.value = native ?: tracker.state.value
    }
}
