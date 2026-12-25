package dev.autobridge.input

import kotlinx.coroutines.delay

/**
 * Experimental [InputBackend] over AOA 2.0 HID, for the controller role only (see [UsbRole]):
 * touch through the experimental HID digitizer and Back/Home through consumer control, aimed at the
 * attached phone's own screen of [targetWidth] x [targetHeight].
 *
 * Deliberately **not** in [TouchRouter]'s chain nor behind Multi-app: on the phone that runs those,
 * it can never be available. Off unless [enabled] says otherwise.
 */
class AoaHidInputBackend(
    transport: AoaTransport,
    private val targetWidth: Int,
    private val targetHeight: Int,
    private val enabled: () -> Boolean,
) : InputBackend {
    private companion object {
        const val TOUCH_ID = 1
        const val CONSUMER_ID = 2
        const val STEP_MS = 10L
    }

    private val protocol = AoaHidProtocol(transport)

    @Volatile
    private var registered = false

    override val isAvailable: Boolean get() = registered && enabled()

    override val capabilities: Set<InputCapability>
        get() = if (!isAvailable) emptySet() else setOf(
            InputCapability.TAP,
            InputCapability.LONG_PRESS,
            InputCapability.SWIPE,
            InputCapability.SCROLL,
            InputCapability.BACK,
            InputCapability.HOME,
        )

    /**
     * Registers the two HID devices. False when off, or the target does not speak AOA 2. Android
     * takes a moment to create the devices; reports sent sooner are lost.
     */
    fun start(): Boolean {
        if (!enabled() || protocol.protocolVersion() < 2) return false
        if (!protocol.register(TOUCH_ID, AoaHidReports.TOUCHSCREEN)) return false
        if (!protocol.register(CONSUMER_ID, AoaHidReports.CONSUMER)) {
            protocol.unregister(TOUCH_ID)
            return false
        }
        registered = true
        return true
    }

    fun stop() {
        if (!registered) return
        registered = false
        protocol.unregister(TOUCH_ID)
        protocol.unregister(CONSUMER_ID)
    }

    override suspend fun tap(x: Float, y: Float): Boolean = stroke(x, y, x, y, 50)

    override suspend fun swipe(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long): Boolean =
        stroke(fromX, fromY, toX, toY, durationMs)

    override suspend fun longPress(x: Float, y: Float, durationMs: Long): Boolean = stroke(x, y, x, y, durationMs)

    override suspend fun back(): Boolean = consumer(AoaHidReports.CONSUMER_BACK)

    override suspend fun home(): Boolean = consumer(AoaHidReports.CONSUMER_HOME)

    private fun touch(down: Boolean, x: Float, y: Float): Boolean = protocol.send(
        TOUCH_ID,
        AoaHidReports.touch(
            listOf(UhidTouchReport.Finger(0, down, x.toInt(), y.toInt())), targetWidth, targetHeight
        )
    )

    private suspend fun stroke(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long): Boolean {
        if (!isAvailable) return false
        val steps = (durationMs / STEP_MS).toInt().coerceIn(1, 500)
        var sent = true
        for (step in 0..steps) {
            val at = step.toFloat() / steps
            sent = touch(true, fromX + (toX - fromX) * at, fromY + (toY - fromY) * at)
            if (!sent) break
            delay(durationMs / steps)
        }
        // Lifted even after a failed move, so no finger is left down.
        return touch(false, toX, toY) && sent
    }

    private fun consumer(usage: Int): Boolean =
        isAvailable && protocol.send(CONSUMER_ID, AoaHidReports.consumer(usage)) &&
            protocol.send(CONSUMER_ID, AoaHidReports.consumer(0))
}
