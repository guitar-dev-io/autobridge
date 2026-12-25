package dev.autobridge.input

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.WindowManager
import androidx.annotation.StringRes
import dev.autobridge.R
import dev.autobridge.core.model.Feature
import dev.autobridge.core.policy.FeaturePolicy
import dev.autobridge.mirror.MirrorCoordinator
import dev.autobridge.settings.MirrorSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

object TouchRouter {
    /** The part of a second a stand-alone fling's swipe covers. */
    private const val FLING_SHARE = 0.1f

    /**
     * Synchronous Android Auto callback bridge for the suspendable backend contract. During a live
     * drag the action is queued behind it and counts as done: a drag only runs with a backend.
     */
    private fun withAvailableBackend(action: suspend (InputBackend) -> Boolean): Boolean =
        LiveDragController.runAfterDrag { runOnBackend(action) } || runOnBackend(action)

    private fun runOnBackend(action: suspend (InputBackend) -> Boolean): Boolean =
        runBlocking(Dispatchers.Default) {
            if (ShizukuInputBackend.isAvailable && action(ShizukuInputBackend)) return@runBlocking true
            if (AccessibilityInputBackend.isAvailable && action(AccessibilityInputBackend)) return@runBlocking true
            false
        }

    private fun withRawBackend(action: suspend (InputBackend) -> Boolean): Boolean =
        runBlocking(Dispatchers.Default) {
            if (MirrorSettings.realTouchEnabled &&
                ShizukuInputBackend.isAvailable &&
                InputCapability.REAL_TOUCH in ShizukuInputBackend.capabilities
            ) {
                action(ShizukuInputBackend)
            } else {
                false
            }
        }

    fun availableCapabilities(): Set<InputCapability> {
        if (!FeaturePolicy.app.isAvailable(Feature.TOUCH)) return emptySet()
        val backends = listOf(ShizukuInputBackend, AccessibilityInputBackend).filter { it.isAvailable }
        return backends.flatMapTo(linkedSetOf()) { it.capabilities }
    }

    /** "Shizuku" is a product name and stays as-is in every language; the other two are localized. */
    fun activeBackendLabel(context: Context): String = when {
        ShizukuInputBackend.isAvailable && ShizukuInputBackend.isHelperActive ->
            context.getString(R.string.input_backend_adb_helper)
        ShizukuInputBackend.isAvailable -> "Shizuku"
        AccessibilityInputBackend.isAvailable -> context.getString(R.string.input_backend_accessibility)
        else -> context.getString(R.string.input_backend_unavailable)
    }

    /** Describes both the privileged sink and the Android Auto source limitation. */
    @StringRes
    fun multiTouchStatusRes(): Int = when {
        ShizukuInputBackend.isRealTouchAvailable -> R.string.car_touch_real_ready
        AccessibilityInputBackend.isAvailable -> R.string.car_touch_accessibility
        ShizukuInputBackend.isPermissionGranted -> R.string.car_touch_shizuku
        else -> R.string.car_touch_off
    }

    fun rawTouchStatusLabel(): String = when {
        ShizukuInputBackend.isRealTouchAvailable && MirrorSettings.realTouchEnabled ->
            "Privileged real-touch sink enabled; host pointer stream required"
        ShizukuInputBackend.isRealTouchAvailable ->
            "Privileged real-touch sink ready; enable it only with a raw pointer source"
        else -> "Real-touch injection unavailable"
    }

    fun tap(context: Context, carX: Float, carY: Float, carWidth: Int, carHeight: Int): Boolean {
        if (!FeaturePolicy.app.isAvailable(Feature.TOUCH)) return false
        val mapped = mapPoint(context, carX, carY, carWidth, carHeight) ?: return false
        return withAvailableBackend { it.tap(mapped.x, mapped.y) }
    }

    fun pinch(
        context: Context,
        carFocusX: Float,
        carFocusY: Float,
        carWidth: Int,
        carHeight: Int,
        scaleFactor: Float
    ): Boolean {
        if (!FeaturePolicy.app.isAvailable(Feature.TOUCH)) return false
        val (phoneWidth, phoneHeight) = phoneDisplaySize(context)
        val focus = DisplayTransform.mapPoint(
            carFocusX, carFocusY, carWidth, carHeight, phoneWidth, phoneHeight
        ) ?: return false
        val gesture = PinchGeometry.forPinch(focus.x, focus.y, scaleFactor, phoneWidth, phoneHeight)
            ?: return false
        return withAvailableBackend { backend ->
            if (InputCapability.PINCH !in backend.capabilities) return@withAvailableBackend false
            backend.twoFingerGesture(gesture)
        }
    }

    /** Raw pointer entry point for a host transport that supplies pointer IDs and actions. */
    fun rawTouchDown(
        context: Context,
        pointerId: Int,
        carX: Float,
        carY: Float,
        carWidth: Int,
        carHeight: Int
    ): Boolean {
        val mapped = mapPoint(context, carX, carY, carWidth, carHeight) ?: return false
        return withRawBackend { it.touchDown(pointerId, mapped.x, mapped.y) }
    }

    fun rawTouchMove(
        context: Context,
        pointerIds: IntArray,
        carXs: FloatArray,
        carYs: FloatArray,
        carWidth: Int,
        carHeight: Int
    ): Boolean {
        if (pointerIds.isEmpty() || pointerIds.size != carXs.size || pointerIds.size != carYs.size) {
            return false
        }
        val (phoneWidth, phoneHeight) = phoneDisplaySize(context)
        val mapped = pointerIds.indices.map { index ->
            DisplayTransform.mapPoint(
                carXs[index], carYs[index], carWidth, carHeight, phoneWidth, phoneHeight
            )
        }
        if (mapped.any { it == null }) return false
        return withRawBackend {
            it.touchMove(
                pointerIds,
                mapped.map { point -> point!!.x }.toFloatArray(),
                mapped.map { point -> point!!.y }.toFloatArray()
            )
        }
    }

    fun rawTouchUp(
        context: Context,
        pointerId: Int,
        carX: Float,
        carY: Float,
        carWidth: Int,
        carHeight: Int
    ): Boolean {
        val mapped = mapPoint(context, carX, carY, carWidth, carHeight) ?: return false
        return withRawBackend { it.touchUp(pointerId, mapped.x, mapped.y) }
    }

    fun rawTouchCancel(): Boolean = withRawBackend { it.touchCancel() }

    fun longPress(context: Context, carX: Float, carY: Float, carWidth: Int, carHeight: Int): Boolean {
        if (!FeaturePolicy.app.isAvailable(Feature.TOUCH)) return false
        val mapped = mapPoint(context, carX, carY, carWidth, carHeight) ?: return false
        return withAvailableBackend { backend ->
            if (InputCapability.LONG_PRESS !in backend.capabilities) return@withAvailableBackend false
            backend.longPress(mapped.x, mapped.y)
        }
    }

    fun systemAction(action: InputBackend.SystemAction): Boolean {
        if (!FeaturePolicy.app.isAvailable(Feature.TOUCH)) return false
        val capability = when (action) {
            InputBackend.SystemAction.BACK -> InputCapability.BACK
            InputBackend.SystemAction.HOME -> InputCapability.HOME
            InputBackend.SystemAction.RECENTS -> InputCapability.RECENTS
        }
        return withAvailableBackend { backend ->
            if (capability !in backend.capabilities) return@withAvailableBackend false
            backend.systemAction(action)
        }
    }

    fun back() = systemAction(InputBackend.SystemAction.BACK)
    fun home() = systemAction(InputBackend.SystemAction.HOME)
    fun recents() = systemAction(InputBackend.SystemAction.RECENTS)

    /**
     * A swipe between two points on the car screen, for hosts that report where a drag started
     * and ended (Android Auto direct mirroring the phone).
     */
    fun swipe(
        context: Context,
        carFromX: Float,
        carFromY: Float,
        carToX: Float,
        carToY: Float,
        carWidth: Int,
        carHeight: Int,
        durationMs: Long
    ): Boolean {
        if (!FeaturePolicy.app.isAvailable(Feature.TOUCH)) return false
        val from = mapPoint(context, carFromX, carFromY, carWidth, carHeight) ?: return false
        val to = mapPoint(context, carToX, carToY, carWidth, carHeight) ?: return false
        return withAvailableBackend { backend ->
            if (InputCapability.SWIPE !in backend.capabilities) return@withAvailableBackend false
            backend.swipe(from.x, from.y, to.x, to.y, durationMs.coerceIn(50L, 2000L))
        }
    }

    /**
     * Follows the driver's finger: the distances come from the host's onScroll, which counts them
     * against the finger. Without a backend that can hold a finger down, each distance becomes a
     * short swipe of its own.
     */
    fun scroll(
        context: Context,
        distanceX: Float,
        distanceY: Float,
        carWidth: Int,
        carHeight: Int
    ): Boolean {
        if (!FeaturePolicy.app.isAvailable(Feature.TOUCH)) return false
        val (width, height) = phoneDisplaySize(context)
        val delta = DisplayTransform.resolve(carWidth, carHeight, width, height)
            ?.mapDelta(-distanceX, -distanceY) ?: return false
        return LiveDragController.moveBy(delta.x, delta.y, width, height) ||
            swipeFromCentre(delta, width, height)
    }

    /** Throws the content on from a drag, or on its own when the drag already ended. */
    fun fling(
        context: Context,
        velocityX: Float,
        velocityY: Float,
        carWidth: Int,
        carHeight: Int
    ): Boolean {
        if (!FeaturePolicy.app.isAvailable(Feature.TOUCH)) return false
        val (width, height) = phoneDisplaySize(context)
        val velocity = DisplayTransform.resolve(carWidth, carHeight, width, height)
            ?.mapDelta(velocityX, velocityY) ?: return false
        return LiveDragController.fling(velocity.x, velocity.y) || swipeFromCentre(
            CoordinateMapper.Point(velocity.x * FLING_SHARE, velocity.y * FLING_SHARE), width, height
        )
    }

    private fun swipeFromCentre(delta: CoordinateMapper.Point, width: Int, height: Int): Boolean {
        val startX = width / 2f
        val startY = height / 2f
        val endX = (startX + delta.x).coerceIn(0f, width - 1f)
        val endY = (startY + delta.y).coerceIn(0f, height - 1f)
        return withAvailableBackend { backend ->
            if (InputCapability.SCROLL !in backend.capabilities) return@withAvailableBackend false
            backend.swipe(startX, startY, endX, endY)
        }
    }

    private fun mapPoint(
        context: Context,
        carX: Float,
        carY: Float,
        carWidth: Int,
        carHeight: Int
    ): CoordinateMapper.Point? {
        val (phoneWidth, phoneHeight) = phoneDisplaySize(context)
        return DisplayTransform.mapPoint(carX, carY, carWidth, carHeight, phoneWidth, phoneHeight)
    }

    private fun phoneDisplaySize(context: Context): Pair<Int, Int> {
        MirrorCoordinator.activeSourceSize?.let { source ->
            return source.width to source.height
        }
        val display = context.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)

        if (display != null && android.os.Build.VERSION.SDK_INT >= 30) {
            val bounds = context.createDisplayContext(display)
                .getSystemService(WindowManager::class.java)
                .currentWindowMetrics
                .bounds
            return bounds.width() to bounds.height()
        }

        if (display != null) {
            @Suppress("DEPRECATION")
            val point = Point()
            @Suppress("DEPRECATION")
            display.getRealSize(point)
            return point.x to point.y
        }

        @Suppress("DEPRECATION")
        val metrics = context.resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }
}
