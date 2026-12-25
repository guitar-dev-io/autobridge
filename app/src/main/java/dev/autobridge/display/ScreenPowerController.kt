package dev.autobridge.display

import dev.autobridge.R
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import dev.autobridge.core.model.Feature
import dev.autobridge.core.policy.FeaturePolicy
import dev.autobridge.input.ShizukuInputBackend
import dev.autobridge.logging.StructuredLog
import dev.autobridge.mirror.MirrorCoordinator
import dev.autobridge.settings.AutoDimDelay
import dev.autobridge.settings.MirrorSettings

/**
 * Best-effort screen power policy for a consented car session: the mirror, or Duo Screen.
 *
 * The normal path uses public WakeLock APIs. When the user explicitly enables the ScreenOnAuto-
 * style option and the Shizuku user service proves the hidden display-power backend, auto-dim
 * turns only the physical panel off instead of locking/sleeping the device. Every stop path
 * restores the panel before releasing the service, and failure falls back to public dimming.
 */
object ScreenPowerController {
    private const val TAG = "AutoBridgeScreenPower"
    private const val WAKE_LOCK_TAG = "AutoBridge:MirrorScreen"
    private const val RECOVER_WAKE_MS = 5_000L

    private val handler = Handler(Looper.getMainLooper())
    private var powerManager: PowerManager? = null
    private var appContext: Context? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var dimApplied = false
    private val panel = PanelPowerLease(
        keepAwake = { acquire(dim = true) },
        turnOff = { ShizukuInputBackend.setPanelPower(on = false) },
        turnOn = { ShizukuInputBackend.restorePanelPower() }
    )
    private var preventScreenSleep = false
    private var autoDimDelay = AutoDimDelay.OFF

    /**
     * Which car session the current policy belongs to.
     *
     * The mirror is not the only session that needs the phone's display kept awake any more: a Duo
     * Screen session's panes live on untrusted VirtualDisplays, which the system stops resuming
     * once the phone sleeps or locks. Both routes go through this one controller because both want
     * the same WakeLock and the same panel, and only one of them is ever on the car display.
     *
     * Ownership exists so the one that did not start it cannot end it: [stopCarSession] is a no-op
     * while the mirror owns the screen. The reverse is deliberate — [stop] always tears down,
     * whoever owns it, because it is also the MOVING/UNKNOWN safety path.
     */
    private enum class Owner { NONE, MIRROR, CAR_SESSION }

    private var owner = Owner.NONE

    /**
     * True while a session that owns this policy is still on the car display. The idle policy asks
     * before darkening anything: a mirror that died without a stop, or a Duo Screen session that
     * ended, must not leave the panel off.
     */
    private val sessionActive: Boolean
        get() = MirrorCoordinator.isMirroring || owner == Owner.CAR_SESSION

    private val dimRunnable = Runnable { applyIdlePolicy() }

    @Synchronized
    fun start(context: Context, preventScreenSleep: Boolean, autoDimDelay: AutoDimDelay) {
        stop()
        SessionHeatLog.start(context)
        appContext = context.applicationContext
        powerManager = context.applicationContext.getSystemService(PowerManager::class.java)
        // A panel restore that failed earlier (Shizuku died while the panel was off) used to end the
        // start here, so the session ran with no wake lock and the phone slept: a black car screen
        // until someone turned the phone on by hand. The session goes on; the panel is woken with
        // a public wake instead, and the lease keeps retrying the privileged restore.
        if (panel.restoreFailed) wakeDisplayPublicly()
        this.preventScreenSleep = preventScreenSleep
        this.autoDimDelay = autoDimDelay

        if (!preventScreenSleep && autoDimDelay == AutoDimDelay.OFF) {
            StructuredLog.w(
                TAG,
                "Phone display wake lock disabled; AUTO_MIRROR may turn black after screen timeout"
            )
            return
        }
        owner = Owner.MIRROR
        acquire(dim = false)
        scheduleDim()
    }

    /**
     * Starts the policy for a non-mirror car session (Duo Screen).
     *
     * `preventScreenSleep` is not read from settings here, unlike the mirror's call: for the mirror
     * a sleeping phone means a black car screen, which is a bad session but still a session, so the
     * user may choose to let it sleep. For Duo Screen a sleeping phone means the system stops
     * resuming the apps *inside the panes* — the session stops working at all — so the WakeLock is
     * part of running it, not a preference. What stays the user's choice is the darkening:
     * [AutoDimDelay] decides when, and `MirrorSettings.screenOffOnAutoDim` decides whether that is
     * the privileged panel-off or public dimming.
     *
     * The delay is [CarSessionDimPolicy]'s, which differs from the configured one in exactly one
     * case; the mirror's own call is untouched.
     */
    @Synchronized
    fun startForCarSession(context: Context) {
        val configured = MirrorSettings.autoDimDelay
        val delay = CarSessionDimPolicy.delay(configured, MirrorSettings.screenOffOnAutoDim)
        if (delay != configured) {
            StructuredLog.i(TAG, "Panel-off is on with no auto-dim delay; using ${delay.seconds}s")
        }
        start(context, preventScreenSleep = true, autoDimDelay = delay)
        if (powerManager != null) owner = Owner.CAR_SESSION
    }

    /** Ends a [startForCarSession] policy. Does nothing once the mirror has taken the screen over. */
    @Synchronized
    fun stopCarSession() {
        if (owner != Owner.CAR_SESSION) return
        stop()
    }

    /** Treat a car-side input event as activity and restart the auto-dim countdown. */
    @Synchronized
    fun userActivity() {
        if (panel.isOff) {
            // Do not wake the phone panel for every car-side gesture. Stop/disconnect restores it.
            return
        }
        // Same for a dimmed phone: using the car must not light it up again.
        if (powerManager == null || dimApplied) return
        if (!preventScreenSleep && autoDimDelay == AutoDimDelay.OFF) return
        if (preventScreenSleep || autoDimDelay != AutoDimDelay.OFF) acquire(dim = false) else release()
        scheduleDim()
    }

    @Synchronized
    fun stop() {
        handler.removeCallbacks(dimRunnable)
        SessionHeatLog.stop()
        // Restore independently of FeaturePolicy: MOVING/UNKNOWN teardown must never leave the
        // physical panel off, even though normal input calls are then denied.
        if (!panel.restore()) {
            StructuredLog.w(TAG, "Panel restore failed; reconnect Shizuku and use Restore phone screen")
        }
        release()
        powerManager = null
        dimApplied = false
        preventScreenSleep = false
        autoDimDelay = AutoDimDelay.OFF
        owner = Owner.NONE
    }

    @Synchronized
    fun statusRes(): Int = when {
        panel.restoreFailed -> R.string.screen_power_restore_failed
        panel.isOff -> R.string.screen_power_panel_off
        powerManager == null -> R.string.screen_power_inactive
        dimApplied -> R.string.screen_power_dimmed
        wakeLock?.isHeld == true -> R.string.screen_power_awake
        else -> R.string.screen_power_system
    }

    /** True when dimming would wait for the phone's own screen timeout, because nothing may do it now. */
    fun needsDimPermission(context: Context): Boolean =
        !panel.isOff && !(MirrorSettings.screenOffOnAutoDim && ScreenOffController.panelOffAvailable()) &&
            !PhoneDimOverlay.isAvailable(context)

    /** Manual idle action is available only for an active, permitted mirror. */
    @Synchronized
    fun dimNow(): Boolean {
        if (powerManager == null || !sessionActive ||
            !FeaturePolicy.app.isAvailable(Feature.SCREEN_OFF)) return false
        handler.removeCallbacks(dimRunnable)
        applyIdlePolicy()
        return panel.isOff || dimApplied
    }

    /** Restoration is always permitted, including after speed loss or failed teardown. */
    @Synchronized
    fun restorePhoneScreen(): Boolean {
        handler.removeCallbacks(dimRunnable)
        if (!panel.restore()) return false
        if (powerManager != null) {
            if (preventScreenSleep || autoDimDelay != AutoDimDelay.OFF) acquire(dim = false) else release()
            scheduleDim()
        }
        return true
    }

    /**
     * The privileged service died. If it had turned the panel off, the panel is still off and the
     * restore it needs is gone: try it (which records the failure for a retry), and wake the
     * display through PowerManager so the car stops showing black.
     */
    @Synchronized
    fun onPrivilegedServiceLost() {
        if (!panel.isOff || powerManager == null) return
        StructuredLog.w(TAG, "Privileged service lost while the panel was off; waking the display")
        panel.restore()
        wakeDisplayPublicly()
    }

    /** The privileged service is back: finish a panel restore that could not run before. */
    @Synchronized
    fun onPrivilegedServiceConnected() {
        if (!panel.restoreFailed) return
        StructuredLog.i(TAG, "Privileged service reconnected; retrying the panel restore")
        restorePhoneScreen()
    }

    /** A short bright wake that also turns the screen on. It does not hold the screen afterwards. */
    @Suppress("DEPRECATION", "Wakelock")
    private fun wakeDisplayPublicly() {
        val manager = powerManager ?: return
        runCatching {
            manager.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "$WAKE_LOCK_TAG:recover"
            ).apply {
                setReferenceCounted(false)
                acquire(RECOVER_WAKE_MS)
            }
        }.onFailure { Log.w(TAG, "Public display wake failed", it) }
    }

    private fun scheduleDim() {
        handler.removeCallbacks(dimRunnable)
        if (autoDimDelay != AutoDimDelay.OFF) {
            handler.postDelayed(dimRunnable, autoDimDelay.seconds * 1_000L)
        }
    }

    @Suppress("DEPRECATION", "Wakelock", "WakelockTimeout")
    @Synchronized
    private fun acquire(dim: Boolean) {
        val manager = powerManager ?: return
        if (!dim) PhoneDimOverlay.hide()
        val level = if (dim) PowerManager.SCREEN_DIM_WAKE_LOCK else PowerManager.SCREEN_BRIGHT_WAKE_LOCK
        val current = wakeLock
        if (current?.isHeld == true && dimApplied == dim) return
        val next = manager.newWakeLock(level, WAKE_LOCK_TAG)
        next.setReferenceCounted(false)
        next.acquire()
        // Avoid a moment with no lock while changing brightness levels.
        if (current?.isHeld == true) runCatching { current.release() }
        wakeLock = next
        dimApplied = dim
        Log.i(TAG, "Screen power policy applied: ${if (dim) "dim" else "awake"}")
    }

    @Synchronized
    private fun applyIdlePolicy() {
        if (powerManager == null || panel.isOff) return
        if (!sessionActive || !FeaturePolicy.app.isAvailable(Feature.SCREEN_OFF)) {
            scheduleDim()
            return
        }
        if (MirrorSettings.screenOffOnAutoDim) {
            if (panel.hide()) {
                StructuredLog.i(TAG, "Privileged panel-only screen-off applied after auto-dim")
                return
            }
            StructuredLog.w(
                TAG,
                "Privileged panel-off unavailable; falling back to public dimming"
            )
        }
        acquire(dim = true)
        appContext?.let { PhoneDimOverlay.show(it, onPhoneTouched = { restorePhoneScreen() }) }
    }

    @Suppress("DEPRECATION")
    private fun release() {
        PhoneDimOverlay.hide()
        wakeLock?.let { lock ->
            if (lock.isHeld) runCatching { lock.release() }
        }
        wakeLock = null
        dimApplied = false
    }
}
