package dev.autobridge.obd

import android.content.Context
import android.os.SystemClock
import dev.autobridge.logging.StructuredLog
import dev.autobridge.obd.profile.VehicleProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

data class ObdState(
    val status: Status = Status.IDLE,
    val adapterName: String? = null,
    val protocol: String? = null,
    /** Why the last attempt ended, while retrying. */
    val message: String? = null,
    /** The readings are made up by [DemoTransport]. Every screen that shows them has to say so. */
    val demo: Boolean = false,
) {
    enum class Status { IDLE, CONNECTING, INITIALIZING, LIVE, RETRYING }
}

/**
 * The one connection to the car's adapter. It lives for the process, not for a screen, so the
 * phone screen and the car screen read the same [telemetry]; [start] and [stop] are the only
 * switches. A dropped link is retried with a growing pause until [stop].
 */
object ObdConnection {
    private const val TAG = "ObdConnection"
    const val AUTO_GIVE_UP_MS = 10 * 60_000L
    /** [ObdState.message] when auto-connect stopped trying; screens show their own wording. */
    const val GAVE_UP = "gave_up"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableState = MutableStateFlow(ObdState())
    private val mutableTelemetry = MutableStateFlow(Telemetry())
    private var job: Job? = null
    private var appContext: Context? = null
    @Volatile private var activePoller: ObdPoller? = null

    /** The make read from the VIN on this connection; [vinAsked] keeps it to one try. */
    @Volatile private var vinMake: String? = null
    @Volatile private var vinAsked = false
    @Volatile private var unlisted: Set<String> = emptySet()

    /** True when the car connected last said it has no reading for [gauge], and sent none. */
    fun isUnreported(gauge: Gauge): Boolean = gauge.id in unlisted && gauge !in telemetry.value.readings

    val state: StateFlow<ObdState> = mutableState.asStateFlow()
    val telemetry: StateFlow<Telemetry> = mutableTelemetry.asStateFlow()

    val isRunning: Boolean get() = job?.isActive == true

    /**
     * Starts the connection when the person has not switched auto-connect off and has chosen an
     * adapter and allowed Bluetooth. Used when the car connects and when a gauges screen opens.
     * Gives up after [AUTO_GIVE_UP_MS] without a live link (the car is off or out of range); the
     * next car connection or screen opening tries again. Returns true when a link is running.
     */
    fun startIfWanted(context: Context): Boolean {
        if (isRunning) return true
        val app = context.applicationContext
        if (!ObdSettings.autoConnect(app)) return false
        val adapter = ObdSettings.adapter(app) ?: return false
        if (ObdPermissions.missing(app).isNotEmpty()) return false
        ObdSettings.applyProfile(app)
        start(app, adapter, ObdSettings.profile(app), giveUpAfterMs = AUTO_GIVE_UP_MS)
        return true
    }

    /**
     * Follows a change of car profile: the gauges take that car's names and zones, and a running
     * link that was asking for another car's readings starts again.
     */
    @Synchronized
    fun carProfileChanged(context: Context) {
        val before = GaugeCatalog.profile.id
        ObdSettings.applyProfile(context)
        if (!isRunning || GaugeCatalog.profile.id == before) return
        if (state.value.demo) return startDemo(context)
        val adapter = ObdSettings.adapter(context) ?: return
        stop()
        start(context, adapter, ObdSettings.profile(context), giveUpAfterMs = AUTO_GIVE_UP_MS)
    }

    /** [giveUpAfterMs]: stop retrying once this long has passed without a live link; null keeps trying. */
    @Synchronized
    fun start(
        context: Context,
        adapter: ObdSettings.Adapter,
        profile: VehicleProfile,
        giveUpAfterMs: Long? = null,
    ) {
        if (isRunning) return
        ObdService.start(context.applicationContext)
        run(context, adapter, profile, giveUpAfterMs)
    }

    /**
     * Runs the made-up car instead of an adapter. Never started on its own or remembered, and ended
     * when a car connects, so made-up numbers cannot be left standing in for real ones on a drive.
     */
    @Synchronized
    fun startDemo(context: Context) {
        stop()
        ObdSettings.applyProfile(context)
        run(context, null, ObdSettings.profile(context), null)
    }

    @Synchronized
    fun stopDemo() {
        if (state.value.demo) stop()
    }

    /** [adapter] is null for the demo. */
    private fun run(context: Context, adapter: ObdSettings.Adapter?, profile: VehicleProfile, giveUpAfterMs: Long?) {
        val app = context.applicationContext
        appContext = app
        mutableTelemetry.value = Telemetry()
        mutableState.value = ObdState(
            ObdState.Status.CONNECTING, adapterName = ObdAdapterMatcher.display(adapter?.name), demo = adapter == null
        )
        job = scope.launch {
            var pause = 1_000L
            var waitingSince = SystemClock.elapsedRealtime()
            while (true) {
                var wasLive = false
                val reason = attempt(app, adapter, profile) { wasLive = true }
                // The clock for giving up starts when the link was last good, not when it began.
                if (wasLive) waitingSince = SystemClock.elapsedRealtime()
                StructuredLog.w(TAG, "OBD link ended: $reason")
                if (giveUpAfterMs != null && SystemClock.elapsedRealtime() - waitingSince > giveUpAfterMs) {
                    StructuredLog.w(TAG, "OBD auto-connect gave up after ${giveUpAfterMs / 1000}s")
                    ObdService.stop(app)
                    mutableTelemetry.value = Telemetry()
                    mutableState.value = ObdState(message = GAVE_UP)
                    return@launch
                }
                mutableState.update {
                    it.copy(status = ObdState.Status.RETRYING, protocol = null, message = reason)
                }
                delay(pause)
                pause = (pause * 2).coerceAtMost(15_000L)
            }
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        appContext?.let { ObdService.stop(it) }
        mutableState.value = ObdState()
        mutableTelemetry.value = Telemetry()
    }

    /** One connection, from opening the link to losing it. Returns why it ended. */
    private suspend fun attempt(
        context: Context,
        adapter: ObdSettings.Adapter?,
        profile: VehicleProfile,
        onLive: () -> Unit,
    ): String {
        val transport =
            if (adapter == null) DemoTransport(SystemClock::elapsedRealtime) else BleTransport(context, adapter.address)
        var reason = "Connection ended"
        vinMake = null
        vinAsked = false
        try {
            coroutineScope {
                val session = ElmSession(transport)
                val worker = launch {
                    try {
                        mutableState.update { it.copy(status = ObdState.Status.CONNECTING, message = null) }
                        transport.connect()
                        mutableState.update { it.copy(status = ObdState.Status.INITIALIZING) }
                        val poller = ObdPoller(session, profile, shownGauges(context)) { gauge, value ->
                            val now = SystemClock.elapsedRealtime()
                            mutableTelemetry.update { it.with(gauge, value, now).refreshDerived(profile.derived, gauge, now) }
                        }
                        poller.initialize(adapter?.let { ObdSettings.lastProtocol(context, it.address) })
                        poller.protocolDigit?.let { if (adapter != null) ObdSettings.setLastProtocol(context, adapter.address, it) }
                        unlisted = poller.unlistedGauges
                        onLive()
                        activePoller = poller
                        mutableState.update {
                            it.copy(status = ObdState.Status.LIVE, protocol = poller.protocol, message = null)
                        }
                        poller.poll()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: ObdTimeoutException) {
                        reason = "The adapter stopped answering"
                    } catch (e: ObdFailure) {
                        reason = e.message ?: reason
                    } catch (e: IOException) {
                        reason = e.message ?: "Bluetooth error"
                    } catch (e: SecurityException) {
                        reason = "Bluetooth permission is missing"
                    } catch (e: Exception) {
                        StructuredLog.w(TAG, "OBD session failed: $e")
                        reason = e.message ?: e.javaClass.simpleName
                    }
                }
                // A dropped link ends the worker; the retry loop in start() then reconnects.
                transport.onClosed = { why ->
                    why?.let { reason = it }
                    worker.cancel()
                }
            }
        } finally {
            activePoller = null
            transport.close()
        }
        return reason
    }

    /**
     * Which gauges are worth asking for: the ones the phone always shows, and any on a page. Read
     * again every couple of seconds, so a gauge put on a page starts without reconnecting.
     */
    private fun shownGauges(context: Context): (String) -> Boolean {
        var shown = emptySet<String>()
        var readAt = Long.MIN_VALUE / 2
        return { id ->
            val now = SystemClock.elapsedRealtime()
            if (now - readAt > 2_000) {
                shown = (GaugePages.phone(ObdSettings.pages(context))).map { it.id }.toSet() +
                    dev.autobridge.board.BoardStore.gauges(context)
                readAt = now
            }
            id in shown
        }
    }

    /**
     * Runs [block] with the gauges paused and the adapter set to the broadcast header, for tools that
     * talk to single modules. Null when the adapter is not live. [block] must leave the header at the
     * broadcast address (7DF) when it ends; the poller assumes it is.
     */
    suspend fun <T> exclusively(block: suspend (ElmSession) -> T): T? = activePoller?.exclusively(block)

    /**
     * What a trouble-code read found. [storedAnswered] is false when the stored-codes request got
     * no real answer, so an empty [stored] then means "unknown", not "none".
     */
    data class DtcReport(
        val stored: List<String>,
        val pending: List<String>,
        val storedAnswered: Boolean = true,
        /** Codes the car keeps until its own tests pass; clearing does not remove them. */
        val permanent: List<String> = emptyList(),
        /** The car, as chosen on the phone; else its make from the gauge set or the VIN; else null. */
        val car: Vehicle? = null,
        /** Whether the check-engine light is on; null when it was not asked or not answered. */
        val checkEngine: Boolean? = null,
    )

    /**
     * Asks every control unit for its stored (03) and pending (07) codes. Null when the adapter is
     * not live, so a caller can say "connect first" instead of waiting on nothing. [full] also
     * asks for the permanent codes (0A), which cars before about 2010 do not have, and for the
     * check-engine light.
     */
    suspend fun readDtcs(full: Boolean = false): DtcReport? {
        val poller = activePoller ?: return null
        return poller.exclusively { session ->
            val can = poller.isCan
            val storedRaw = session.request("03", 4_000)
            val stored = DtcParser.parse(storedRaw, 0x43, can)
            val pending = DtcParser.parse(session.request("07", 4_000), 0x47, can)
            val light = if (full) DtcParser.checkEngineLight(optional(session, "0101")) else null
            val kept = if (full) DtcParser.parse(optional(session, "0A"), 0x4A, can) else emptyList()
            DtcReport(
                stored, pending,
                storedAnswered = DtcParser.answered(storedRaw, 0x43),
                permanent = kept,
                checkEngine = light,
                car = appContext?.let(ObdSettings::vehicle)
                    ?: (GaugeCatalog.profile.knownMake ?: makeFromVin(session))?.let { Vehicle(it) },
            )
        }
    }

    /** An answer that is nice to have: silence is an empty answer rather than a failed read. */
    private suspend fun optional(session: ElmSession, command: String): String = try {
        session.request(command, 4_000)
    } catch (_: ObdTimeoutException) {
        ""
    }

    private suspend fun makeFromVin(session: ElmSession): String? {
        if (!vinAsked) {
            vinAsked = true
            vinMake = VinMake.fromReply(optional(session, VinMake.REQUEST))
        }
        return vinMake
    }

    /**
     * Clears the stored codes, the freeze frame and the readiness monitors (service 04). True when
     * the car confirmed with 44. The caller is expected to have asked the person first.
     */
    suspend fun clearDtcs(): Boolean? {
        val poller = activePoller ?: return null
        return poller.exclusively { session ->
            session.request("04", 5_000).uppercase().replace(" ", "").contains("44")
        }
    }
}
