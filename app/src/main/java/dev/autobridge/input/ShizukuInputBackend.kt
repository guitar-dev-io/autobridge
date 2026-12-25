package dev.autobridge.input

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import dev.autobridge.core.model.Feature
import dev.autobridge.core.policy.FeaturePolicy
import dev.autobridge.display.ScreenPowerController
import dev.autobridge.mirror.MirrorCoordinator
import dev.autobridge.shizuku.AdbHelperTools
import dev.autobridge.shizuku.ShizukuGrant
import rikka.shizuku.Shizuku
import kotlin.concurrent.thread

/**
 * Privileged backend bound through a Shizuku user service. Basic shell `input` gestures remain
 * separate from the optional panel-power and real pointer capabilities, which are reported only
 * after the remote service probes its hidden APIs successfully.
 */
object ShizukuInputBackend : InputBackend {
    private const val TAG = "AutoBridgeShizuku"
    const val REQUEST_CODE = 9100
    private const val SERVICE_VERSION = 3

    @Volatile
    private var remote: IShizukuTouchService? = null
    @Volatile
    private var remoteBinder: IBinder? = null

    /** The same controls from AutoBridge's own ADB helper, which needs no Shizuku. */
    @Volatile
    private var helper: IShizukuTouchService? = null

    private val active: IShizukuTouchService? get() = remote ?: helper

    /** Whether the phone is controlled through the ADB helper rather than through Shizuku. */
    val isHelperActive: Boolean get() = remote == null && helper != null

    init {
        AdbHelperTools.listen { binder ->
            val service = IShizukuTouchService.Stub.asInterface(binder)
            val linked = runCatching {
                binder.linkToDeath({
                    if (helper === service) {
                        helper = null
                        Log.w(TAG, "ADB helper is gone")
                        ScreenPowerController.onPrivilegedServiceLost()
                    }
                }, 0)
            }.isSuccess
            if (linked) {
                helper = service
                Log.i(TAG, "ADB helper connected")
                ScreenPowerController.onPrivilegedServiceConnected()
                if (MirrorCoordinator.isMirroring) prepareTouch()
            }
        }
    }

    /**
     * Has the virtual touch screen made before it is needed: Android takes about a second to take a
     * new one up, and the first tap from the car was lost to that.
     */
    fun prepareTouch() {
        thread(name = "PrepareTouch", isDaemon = true) { isRealTouchAvailable }
    }

    private val deathRecipient = IBinder.DeathRecipient {
        remote = null
        remoteBinder = null
        Log.w(TAG, "Shizuku touch service binder died")
        // A panel this service turned off stays off when it dies; get the display back.
        ScreenPowerController.onPrivilegedServiceLost()
    }

    private val basicCapabilities = setOf(
        InputCapability.TAP,
        InputCapability.LONG_PRESS,
        InputCapability.SWIPE,
        InputCapability.SCROLL,
        InputCapability.FLING,
        InputCapability.BACK,
        InputCapability.HOME,
        InputCapability.RECENTS
    )

    override val capabilities: Set<InputCapability>
        get() = buildSet {
            addAll(basicCapabilities)
            if (isRealTouchAvailable) add(InputCapability.REAL_TOUCH)
        }

    private fun userServiceArgs(context: Context) = Shizuku.UserServiceArgs(
        ComponentName(context.packageName, ShizukuTouchService::class.java.name)
    )
        .daemon(false)
        .processNameSuffix("touch")
        .debuggable(false)
        .version(SERVICE_VERSION)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            clearRemote("replaced by a new connection")
            if (!binder.pingBinder()) {
                Log.w(TAG, "Shizuku touch service binder is not alive")
                return
            }
            runCatching { binder.linkToDeath(deathRecipient, 0) }
                .onFailure {
                    Log.w(TAG, "Could not monitor Shizuku touch binder", it)
                    return@onFailure
                }
            remoteBinder = binder
            remote = IShizukuTouchService.Stub.asInterface(binder)
            Log.i(TAG, "Shizuku privileged service connected: ${remote != null}")
            ScreenPowerController.onPrivilegedServiceConnected()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            clearRemote("service disconnected")
            ScreenPowerController.onPrivilegedServiceLost()
        }
    }

    /** Shared with Duo Screen, which gates its privileged ops on the very same grant. */
    val isPermissionGranted: Boolean
        get() = ShizukuGrant.isGranted

    private val isConnected: Boolean
        get() = helper != null || (remote != null && isPermissionGranted)

    override val isAvailable: Boolean
        get() = FeaturePolicy.app.isAvailable(Feature.TOUCH) &&
            FeaturePolicy.app.isAvailable(Feature.SHIZUKU) &&
            isConnected

    val isPanelPowerAvailable: Boolean
        get() = active != null && invokeRemote("display power capability") {
            it.isDisplayPowerControlAvailable()
        }

    val isRealTouchAvailable: Boolean
        get() = active != null && invokeRemote("real touch capability") {
            it.isRealTouchAvailable()
        }

    fun requestPermission() {
        if (Shizuku.pingBinder() && !isPermissionGranted) Shizuku.requestPermission(REQUEST_CODE)
    }

    fun bind(context: Context) {
        if (!isPermissionGranted || remote != null) return
        runCatching { Shizuku.bindUserService(userServiceArgs(context), connection) }
            .onFailure { Log.w(TAG, "bindUserService failed", it) }
    }

    fun unbind(context: Context) {
        // Cleanup happens before dropping the binder so a service teardown cannot leave the panel
        // off or a pointer stream held down.
        restorePanelPower()
        cancelRealTouch()
        clearRemote("explicit unbind")
        runCatching { Shizuku.unbindUserService(userServiceArgs(context), connection, true) }
            .onFailure { Log.w(TAG, "unbindUserService failed", it) }
    }

    fun setPanelPower(on: Boolean): Boolean {
        if (!isConnected || !FeaturePolicy.app.isAvailable(Feature.SHIZUKU)) return false
        return invokeRemote("set panel power=$on") { it.setDisplayPower(on) }
    }

    /** Cleanup operation intentionally bypasses the normal TOUCH policy gate. */
    fun restorePanelPower(): Boolean = invokeRemote("restore panel power") {
        it.setDisplayPower(true)
    }

    fun cancelRealTouch(): Boolean = invokeRemote("cancel real touch") {
        it.touchCancel()
    }

    /**
     * One-finger stream for [LiveDragController], which checks the policy and the capability before
     * a drag starts. Not gated here, so a drag can still be lifted after the policy closes.
     */
    fun dragDown(x: Int, y: Int): Boolean = invokeRemote("drag down") { it.touchDown(0, x, y) }

    fun dragMove(x: Int, y: Int): Boolean = invokeRemote("drag move") {
        it.touchMove(intArrayOf(0), intArrayOf(x), intArrayOf(y))
    }

    fun dragUp(x: Int, y: Int): Boolean = invokeRemote("drag up") { it.touchUp(0, x, y) }

    /**
     * Runs a bounded shell command in the Shizuku shell-UID process, returning its combined output
     * or null. Bypasses the TOUCH feature gate: this is used for installation setup, not input
     * injection, and must work before any touch capability is relevant.
     */
    fun runShellCommand(args: List<String>, timeoutMs: Long = 8_000L): String? {
        val service = remote ?: return null
        return runCatching { service.runShellCommand(args.toTypedArray(), timeoutMs) }
            .onFailure {
                clearRemote("runShellCommand failed")
                Log.w(TAG, "Shizuku runShellCommand failed", it)
            }
            .getOrNull()
    }

    private fun clearRemote(reason: String) {
        val binder = remoteBinder
        remote = null
        remoteBinder = null
        if (binder != null) runCatching { binder.unlinkToDeath(deathRecipient, 0) }
        Log.d(TAG, "Shizuku privileged remote cleared: $reason")
    }

    private fun allowed(): Boolean = FeaturePolicy.app.isAvailable(Feature.TOUCH)

    private inline fun invokeRemote(
        operation: String,
        call: (IShizukuTouchService) -> Boolean
    ): Boolean {
        val service = active ?: return false
        return runCatching { call(service) }.onFailure {
            // A helper that died clears itself; one failed call does not end it.
            if (service === remote) clearRemote("$operation failed")
            Log.w(TAG, "Shizuku $operation failed", it)
        }.getOrDefault(false)
    }

    override suspend fun tap(x: Float, y: Float): Boolean {
        if (!allowed()) return false
        return invokeRemote("tap") { it.tap(x.toInt(), y.toInt()) }
    }

    override suspend fun swipe(
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        durationMs: Long
    ): Boolean {
        if (!allowed()) return false
        return invokeRemote("swipe") {
            it.swipe(fromX.toInt(), fromY.toInt(), toX.toInt(), toY.toInt(), durationMs)
        }
    }

    override suspend fun longPress(x: Float, y: Float, durationMs: Long): Boolean =
        swipe(x, y, x, y, durationMs)

    override suspend fun touchDown(pointerId: Int, x: Float, y: Float): Boolean {
        if (!allowed() || !isRealTouchAvailable) return false
        return invokeRemote("touch down") { it.touchDown(pointerId, x.toInt(), y.toInt()) }
    }

    override suspend fun touchMove(pointerIds: IntArray, xs: FloatArray, ys: FloatArray): Boolean {
        if (!allowed() || !isRealTouchAvailable ||
            pointerIds.size != xs.size || pointerIds.size != ys.size
        ) return false
        return invokeRemote("touch move") {
            it.touchMove(
                pointerIds,
                xs.map(Float::toInt).toIntArray(),
                ys.map(Float::toInt).toIntArray()
            )
        }
    }

    override suspend fun touchUp(pointerId: Int, x: Float, y: Float): Boolean {
        if (!allowed() || !isRealTouchAvailable) return false
        return invokeRemote("touch up") { it.touchUp(pointerId, x.toInt(), y.toInt()) }
    }

    override suspend fun touchCancel(): Boolean = cancelRealTouch()

    override suspend fun back(): Boolean = keyevent(4)
    override suspend fun home(): Boolean = keyevent(3)
    override suspend fun recentApps(): Boolean = keyevent(187)

    override suspend fun systemAction(action: InputBackend.SystemAction): Boolean = when (action) {
        InputBackend.SystemAction.BACK -> back()
        InputBackend.SystemAction.HOME -> home()
        InputBackend.SystemAction.RECENTS -> recentApps()
    }

    private suspend fun keyevent(keyCode: Int): Boolean {
        if (!allowed()) return false
        return invokeRemote("keyevent") { it.keyevent(keyCode) }
    }
}
