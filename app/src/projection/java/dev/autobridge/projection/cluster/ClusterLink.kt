package dev.autobridge.projection.cluster

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import dev.autobridge.aareceiver.DisplayRole
import dev.autobridge.aareceiver.EndReason
import dev.autobridge.aareceiver.NavigationInfo
import dev.autobridge.aareceiver.ReceiverConfig
import dev.autobridge.aareceiver.ReceiverListener
import dev.autobridge.aareceiver.ReceiverSession
import dev.autobridge.aareceiver.SessionStage
import dev.autobridge.aareceiver.VideoSpec
import dev.autobridge.car.CarConnectionMonitor
import dev.autobridge.design.ThemeHolder
import dev.autobridge.logging.StructuredLog
import dev.autobridge.remotestream.H264Decoder
import dev.autobridge.remotestream.ReconnectPolicy
import dev.autobridge.safety.ParkingStateStore
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** What the receiver is doing. [problem] says why while [phase] is RETRYING or FAILED. */
data class ClusterState(
    val phase: Phase = Phase.OFF,
    val problem: Problem? = null,
    /** Pictures that have put at least one frame on their surface in this session. */
    val showing: Set<DisplayRole> = emptySet(),
    val clusterRefused: Boolean = false,
    val navigation: NavigationInfo = NavigationInfo(),
) {
    enum class Phase { OFF, CONNECTING, LIVE, RETRYING, FAILED }

    enum class Problem {
        NO_IDENTITY, IDENTITY_EXPIRED, IDENTITY_REJECTED, NO_ADDRESS, CAR_CONNECTED, NO_ANDROID_AUTO,
        NOT_LISTENING, UNREACHABLE, LINK_LOST, VERSION_REFUSED, PHONE_CLOSED, PROTOCOL, DECODER;

        /** Trying again by itself can help. The others need the user to change something first. */
        val passes: Boolean get() = this in setOf(CAR_CONNECTED, NOT_LISTENING, UNREACHABLE, LINK_LOST, PROTOCOL, DECODER)
    }

    /** True when no map picture is going to come without the user doing something. */
    val unsupported: Boolean get() = clusterRefused || phase == Phase.FAILED
}

/**
 * The one Android Auto session of this process and the decoders behind its two pictures.
 *
 * Screens [acquire] it while they are on, and bind a surface per picture; the frames go from the
 * decoder straight to that surface. The session outlives a rotation or a change of screen, and the
 * cluster stream is only asked for while something shows it.
 *
 * Main thread, except where noted.
 */
@SuppressLint("StaticFieldLeak") // Only ever the application context.
object ClusterLink {
    private const val TAG = "AutoBridgeCluster"
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val SELF_START_WAIT_MS = 20_000

    /** The link stays up this long with no screen on it: long enough for one to hand over to the next. */
    private const val LINGER_MS = 5_000L
    private const val WATCH_MS = 500L

    /** How long to wait for a first frame before asking for a key frame, and the longest wait. */
    private const val FIRST_ASK_MS = 4_000L
    private const val LAST_ASK_MS = 30_000L

    /** A session that lasted this long was a working one; the next failure starts the delays afresh. */
    private const val PROVEN_MS = 10_000L

    private val main = Handler(Looper.getMainLooper())
    private val states = MutableStateFlow(ClusterState())
    val state: StateFlow<ClusterState> = states.asStateFlow()

    private val owners = HashSet<Any>()
    private var context: Context? = null
    @Volatile private var worker: Worker? = null

    private val outputs = DisplayRole.entries.associateWith { Output(it) }

    // --- screens ---

    /** Keeps the link up for [owner], connecting if it is not. */
    fun acquire(context: Context, owner: Any) {
        this.context = context.applicationContext
        main.removeCallbacks(linger)
        // Coming in afresh tries again even after a failure: the cause may have been put right.
        val afresh = owners.isEmpty()
        owners += owner
        if (worker == null && (afresh || states.value.phase != ClusterState.Phase.FAILED)) connect()
        main.removeCallbacks(watch)
        main.post(watch)
    }

    fun release(owner: Any) {
        if (!owners.remove(owner) || owners.isNotEmpty()) return
        main.postDelayed(linger, LINGER_MS)
    }

    /** Tries again now, also after a failure that ended the automatic attempts. */
    fun retry() {
        disconnect()
        if (owners.isNotEmpty()) connect()
    }

    private val linger = Runnable {
        main.removeCallbacks(watch)
        disconnect()
        states.value = ClusterState()
    }

    private fun connect() {
        val app = context ?: return
        states.value = ClusterState(ClusterState.Phase.CONNECTING)
        worker = Worker(app).also { it.start() }
    }

    private fun disconnect() {
        worker?.shutDown()
        worker = null
        outputs.values.forEach { it.reset() }
    }

    // --- pictures ---

    /**
     * Sends [role]'s picture to [surface] until [unbind]. The latest binding wins, so a new screen
     * takes the picture over before the old one has let go. [onSize] comes on a decoder thread.
     */
    fun bind(role: DisplayRole, surface: Surface, owner: Any, onSize: (Int, Int) -> Unit) =
        outputs.getValue(role).bind(surface, owner, onSize)

    /** On return nothing draws on [owner]'s surface any more. Ignored if another has taken over. */
    fun unbind(role: DisplayRole, owner: Any) = outputs.getValue(role).unbind(owner)

    /** A touch on the main picture, in its own pixels. There is none for the cluster: it takes none. */
    fun touch(action: ReceiverSession.TouchAction, x: Int, y: Int) { worker?.session?.touch(action, x, y) }

    /** The size a picture is asked for in, known before the first frame. */
    fun offeredSize(context: Context, role: DisplayRole): Pair<Int, Int> =
        (if (role == DisplayRole.MAIN) ClusterStore.mainSize(context) else ClusterStore.clusterSize(context)).let { it.width to it.height }

    private class Output(val role: DisplayRole) {
        private var surface: Surface? = null
        private var owner: Any? = null
        @Volatile private var onSize: (Int, Int) -> Unit = { _, _ -> }
        @Volatile private var size: Pair<Int, Int>? = null
        private var decodedAtBind = 0L
        private var askAtMs = 0L
        private var askWaitMs = FIRST_ASK_MS

        private val decoder: H264Decoder = H264Decoder(
            onVideoSize = { width, height -> size = width to height; onSize(width, height) },
            onGap = { worker?.session?.requestKeyFrame(role) },
            // Reported on the codec's own thread, which a stop from there would tear down under it.
            onError = { reason ->
                main.post {
                    StructuredLog.w(TAG, "$role decoder: $reason")
                    dropCodec()
                    worker?.session?.requestKeyFrame(role)
                }
            },
        )

        private fun dropCodec() = decoder.stop()

        fun submit(unit: ByteArray) { decoder.submit(unit) }

        fun bind(surface: Surface, owner: Any, onSize: (Int, Int) -> Unit) {
            this.surface = surface
            this.owner = owner
            this.onSize = onSize
            size?.let { (width, height) -> onSize(width, height) }
            decodedAtBind = decoder.framesDecoded
            decoder.setSurface(surface)
            applyWanted()
            // A map that stands still sends nothing, and the new surface would stay empty.
            worker?.session?.requestKeyFrame(role)
            startAsking()
        }

        fun unbind(owner: Any) {
            if (this.owner !== owner) return
            this.owner = null
            surface = null
            onSize = { _, _ -> }
            decoder.setSurface(null)
            states.update { it.copy(showing = it.showing - role) }
            applyWanted()
        }

        /** The cluster stream stops at the phone while nobody shows it; the main one is the session. */
        fun applyWanted() {
            if (role == DisplayRole.CLUSTER) worker?.session?.setWanted(role, surface != null)
        }

        /** A new session starts at a key frame of its own, so the old codec state is dropped. */
        fun reset() {
            decoder.stop()
            size = null
            decodedAtBind = decoder.framesDecoded
            startAsking()
        }

        fun watch() {
            if (surface == null) return
            val drawn = decoder.framesDecoded > decodedAtBind
            if (drawn != role in states.value.showing) {
                states.update { it.copy(showing = if (drawn) it.showing + role else it.showing - role) }
            }
            if (drawn || states.value.phase != ClusterState.Phase.LIVE) return
            // Asking starts the phone's encoder over, so a slow phone that is asked too often never
            // gets a first frame out. Each wait is twice the one before.
            val now = SystemClock.uptimeMillis()
            if (now < askAtMs) return
            worker?.session?.requestKeyFrame(role)
            askWaitMs = (askWaitMs * 2).coerceAtMost(LAST_ASK_MS)
            askAtMs = now + askWaitMs
        }

        private fun startAsking() {
            askWaitMs = FIRST_ASK_MS
            askAtMs = SystemClock.uptimeMillis() + askWaitMs
        }
    }

    private val watch = object : Runnable {
        override fun run() {
            outputs.values.forEach { it.watch() }
            worker?.session?.let {
                it.setNight(!ThemeHolder.palette.isLight)
                it.setParked(ParkingStateStore.isParked)
            }
            main.postDelayed(this, WATCH_MS)
        }
    }

    // --- the link ---

    /** Connects, runs sessions and waits between them, until it is shut down or gives up. */
    private class Worker(private val context: Context) : Thread("AutoBridge-Cluster") {
        @Volatile var session: ReceiverSession? = null
        private val stopping = CountDownLatch(1)
        @Volatile private var opening: java.io.Closeable? = null
        private var liveSince = 0L

        fun shutDown() {
            stopping.countDown()
            session?.close()
            // Socket and server socket closes make a blocking connect or accept return at once.
            runCatching { opening?.close() }
        }

        private val stopped get() = stopping.count == 0L

        /** State writes from a worker that has been replaced are dropped. */
        private fun report(change: (ClusterState) -> ClusterState) {
            main.post { if (worker === this) states.update(change) }
        }

        override fun run() {
            var attempt = 0
            while (!stopped) {
                liveSince = 0L
                val problem = runCatching { once() }.getOrElse { error ->
                    StructuredLog.w(TAG, "Link failed: ${error.javaClass.simpleName}")
                    ClusterState.Problem.LINK_LOST
                } ?: return
                session = null
                if (stopped) return
                StructuredLog.i(TAG, "Session over: $problem")
                if (!problem.passes) {
                    report { ClusterState(ClusterState.Phase.FAILED, problem, clusterRefused = it.clusterRefused) }
                    main.post { if (worker === this) { worker = null; outputs.values.forEach { it.reset() } } }
                    return
                }
                if (liveSince != 0L && System.nanoTime() / 1_000_000 - liveSince > PROVEN_MS) attempt = 0
                attempt++
                report { ClusterState(ClusterState.Phase.RETRYING, problem, clusterRefused = it.clusterRefused) }
                val reset = CountDownLatch(1)
                main.post { if (worker === this) outputs.values.forEach { it.reset() }; reset.countDown() }
                reset.await(2, TimeUnit.SECONDS)
                stopping.await(ReconnectPolicy.delayMs(attempt), TimeUnit.MILLISECONDS)
            }
        }

        /** One attempt from settings to the end of the session. Null once shut down. */
        private fun once(): ClusterState.Problem? {
            val identity = ClusterStore.identity(context) ?: return ClusterState.Problem.NO_IDENTITY
            if (!identity.isValidAt(Date())) return ClusterState.Problem.IDENTITY_EXPIRED
            report { it.copy(phase = ClusterState.Phase.CONNECTING) }
            val (socket, problem) = open()
            if (stopped) { socket?.close(); return null }
            if (socket == null) return problem
            socket.tcpNoDelay = true
            val running = ReceiverSession(
                socket.getInputStream(), socket.getOutputStream(), socket, identity.sslContext(), config(), listener,
                night = !ThemeHolder.palette.isLight,
                // The app's policy store reports every car as parked; the phone is told what is known.
                parked = ParkingStateStore.isParked,
            )
            session = running
            main.post { if (worker === this) outputs.values.forEach { it.applyWanted() } }
            // shutDown may have run before the session was there for it to close.
            if (stopped) running.close()
            return when (running.run()) {
                EndReason.LOCAL -> null
                EndReason.PHONE_CLOSED -> ClusterState.Problem.PHONE_CLOSED
                EndReason.IDENTITY_REJECTED -> ClusterState.Problem.IDENTITY_REJECTED
                EndReason.VERSION_REFUSED -> ClusterState.Problem.VERSION_REFUSED
                EndReason.LINK_LOST -> ClusterState.Problem.LINK_LOST
                EndReason.PROTOCOL -> ClusterState.Problem.PROTOCOL
            }
        }

        private fun open(): Pair<Socket?, ClusterState.Problem?> {
            if (ClusterStore.peer(context) == ClusterPeer.OTHER_PHONE) {
                val address = ClusterEndpoint.parse(ClusterStore.host(context)) ?: return null to ClusterState.Problem.NO_ADDRESS
                return dial(address, ClusterState.Problem.UNREACHABLE)
            }
            // Android Auto runs one session at a time, and the car has it.
            if (CarConnectionMonitor.isHostConnected) return null to ClusterState.Problem.CAR_CONNECTED
            return when (AndroidAutoProbe.of(context).selfStart) {
                AndroidAutoProbe.SelfStart.NOT_INSTALLED -> null to ClusterState.Problem.NO_ANDROID_AUTO
                AndroidAutoProbe.SelfStart.AVAILABLE -> invite()
                AndroidAutoProbe.SelfStart.BLOCKED ->
                    dial(ClusterEndpoint("127.0.0.1", ClusterStore.HEAD_UNIT_PORT), ClusterState.Problem.NOT_LISTENING)
            }
        }

        private fun dial(address: ClusterEndpoint, otherwise: ClusterState.Problem): Pair<Socket?, ClusterState.Problem?> {
            val socket = Socket().also { opening = it }
            return runCatching {
                socket.connect(InetSocketAddress(address.host, address.port), CONNECT_TIMEOUT_MS)
                socket to null
            }.getOrElse { socket.close(); null to otherwise }
        }

        /** Listens on this phone only and has Android Auto connect to it. */
        private fun invite(): Pair<Socket?, ClusterState.Problem?> =
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                opening = server
                server.soTimeout = SELF_START_WAIT_MS
                if (!AndroidAutoProbe.startSelfProjection(context, server.localPort)) return null to ClusterState.Problem.NOT_LISTENING
                runCatching { server.accept() to null }.getOrElse { null to ClusterState.Problem.NOT_LISTENING }
            }

        private fun config(): ReceiverConfig {
            val theme = ClusterStore.theme(context)
            return ReceiverConfig(
                main = VideoSpec(ClusterStore.mainSize(context), density = 160, theme = theme),
                cluster = VideoSpec(ClusterStore.clusterSize(context), density = 140, theme = theme),
            )
        }

        private val listener = object : ReceiverListener {
            override fun onStage(stage: SessionStage) {
                StructuredLog.i(TAG, "Session: $stage")
                if (stage != SessionStage.READY) return
                liveSince = System.nanoTime() / 1_000_000
                report { it.copy(phase = ClusterState.Phase.LIVE, problem = null, clusterRefused = false) }
            }

            override fun onVideo(role: DisplayRole, unit: ByteArray) {
                if (worker === this@Worker) outputs.getValue(role).submit(unit)
            }

            override fun onNavigation(info: NavigationInfo) = report { it.copy(navigation = info) }

            override fun onClusterRefused() {
                StructuredLog.w(TAG, "The phone did not open the cluster display")
                report { it.copy(clusterRefused = true) }
            }
        }
    }
}
