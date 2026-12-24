package dev.autobridge.boxmode.poc

import dev.autobridge.boxmode.layout.BoxLayout
import dev.autobridge.boxmode.layout.BoxPreset
import dev.autobridge.boxmode.layout.BoxScreen
import dev.autobridge.boxmode.safety.BoxSafetyGate
import dev.autobridge.boxmode.safety.VehicleSignals

enum class Tone { NEEDS_CAR, READY, WAITING, PLAYING }

/** What the phone screen says about the connection. */
sealed interface LinkStatus {
    data object Idle : LinkStatus
    data class Listening(val port: Int) : LinkStatus
    data object Connecting : LinkStatus
    data class Connected(val car: String, val projecting: Boolean) : LinkStatus
    data class Retrying(val seconds: Long) : LinkStatus
    data object GaveUp : LinkStatus
    data object CarEnded : LinkStatus
    data object Refused : LinkStatus
    data class Unsupported(val what: String) : LinkStatus
    data object NoUsb : LinkStatus
    data object UsbDenied : LinkStatus
    data object BluetoothOff : LinkStatus
    data object BluetoothDenied : LinkStatus
    data object NotPaired : LinkStatus
    data object WifiOff : LinkStatus
    data object WifiNotJoined : LinkStatus
    data object NoCertificate : LinkStatus
    data class NeedsApproval(val fingerprint: String) : LinkStatus
}

/**
 * The state every screen shows: the car's and the phone's preview. Main thread only.
 *
 * It outlives the car screen, which is torn down whenever the car takes its display back, so the
 * driver returns to the same layout.
 */
object BoxState {
    const val DASHBOARD = 1
    const val AUDIO = 2
    const val SKETCH = 3
    private val parkedOnly = setOf(SKETCH)

    private val listeners = LinkedHashSet<() -> Unit>()
    private var arrangement = BoxLayout(BoxScreen(1280, 720, 160), listOf(DASHBOARD, AUDIO, SKETCH), BoxPreset.DUO_50_50)

    var signals = VehicleSignals()
        set(value) {
            field = value
            // A locked pane must not be left covering the whole screen, with no way back to the rest.
            arrangement.fullscreen?.takeUnless(::mayTouch)?.let { arrangement = arrangement.toggleFullscreen(it) }
            changed()
        }
    var tone = Tone.NEEDS_CAR
        set(value) { field = value; changed() }
    var status: LinkStatus = LinkStatus.Idle
        set(value) { field = value; changed() }

    /** Set by the service while a session is up. */
    var onToneButton: () -> Unit = {}

    val parked: Boolean get() = BoxSafetyGate.isParked(signals)

    fun layoutFor(screen: BoxScreen): BoxLayout = arrangement.on(screen)
    fun mayTouch(pane: Int): Boolean = pane !in parkedOnly || parked

    fun nextPreset(shown: BoxPreset) = arrange(arrangement.withPreset(BoxPreset.entries[(shown.ordinal + 1) % BoxPreset.entries.size]))
    fun swap() = arrange(arrangement.swapped())
    fun toggleFullscreen(pane: Int) = arrange(arrangement.toggleFullscreen(pane))
    fun home() { arrangement.fullscreen?.let(::toggleFullscreen) }

    fun observe(listener: () -> Unit) { listeners += listener }
    fun unobserve(listener: () -> Unit) { listeners -= listener }

    private fun arrange(next: BoxLayout) {
        arrangement = next
        changed()
    }

    private fun changed() = listeners.toList().forEach { it() }
}
