package dev.autobridge.aareceiver

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException

/** How far a session has got. */
enum class SessionStage { VERSION, SECURING, DISCOVERY, READY }

/** Why a session is over. */
enum class EndReason {
    /** [ReceiverSession.close] was called. */
    LOCAL,
    /** The phone said goodbye, e.g. because Android Auto was closed on it. */
    PHONE_CLOSED,
    /** The phone (or this side) refused the other's certificate. */
    IDENTITY_REJECTED,
    /** The phone speaks no version this receiver does. */
    VERSION_REFUSED,
    /** The link broke, or the phone stopped answering. */
    LINK_LOST,
    /** The phone sent something this receiver cannot follow. */
    PROTOCOL,
}

/** Callbacks come on the session's own threads and must not block. */
interface ReceiverListener {
    fun onStage(stage: SessionStage) {}
    fun onStream(role: DisplayRole, streaming: Boolean) {}

    /** One H.264 access unit, Annex-B; every key frame carries its parameter sets. */
    fun onVideo(role: DisplayRole, unit: ByteArray) {}
    fun onNavigation(info: NavigationInfo) {}

    /** The phone shows its main screen but never opened the cluster display it was offered. */
    fun onClusterRefused() {}
}

/**
 * One Android Auto session, seen from the head unit.
 *
 * [run] reads the link on the calling thread until the session ends. Everything else may be called
 * from any thread and returns at once: writes go through one scheduler thread, never the caller's.
 */
class ReceiverSession(
    private val input: InputStream,
    private val output: OutputStream,
    private val link: Closeable,
    private val ssl: SSLContext,
    private val config: ReceiverConfig,
    private val listener: ReceiverListener,
    /** Night and driving status at the moment the phone subscribes; see [setNight], [setParked]. */
    @Volatile private var night: Boolean = false,
    @Volatile private var parked: Boolean = false,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val lock = Any()
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "AutoBridge-AaSend").apply { isDaemon = true } }
    private val tls = TlsLink(ssl)
    private var secured = false
    private val ended = AtomicReference<EndReason?>(null)
    @Volatile private var lastReceivedMs = clock()
    @Volatile private var mainSetUpMs = 0L
    private var refusalReported = false
    private var navigation = NavigationInfo()
    private val sensors = HashSet<Int>()

    private val videos: Map<Int, VideoChannel> = buildMap {
        put(Services.MAIN_VIDEO, video(DisplayRole.MAIN, Services.MAIN_VIDEO))
        if (config.cluster != null) put(Services.CLUSTER_VIDEO, video(DisplayRole.CLUSTER, Services.CLUSTER_VIDEO))
    }
    private var audioSession = 0

    private fun video(role: DisplayRole, channel: Int) = VideoChannel(
        role,
        send = { type, payload -> send(channel, type, payload) },
        onStream = { listener.onStream(role, it) },
        onUnit = { listener.onVideo(role, it) },
    )

    /** Runs the session to its end and says why it ended. Call once. */
    fun run(): EndReason {
        try {
            worker.scheduleWithFixedDelay(::tick, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)
            listener.onStage(SessionStage.VERSION)
            send(Services.CONTROL, VERSION_REQUEST, byteArrayOf(0, MAJOR, 0, MINOR), encrypted = false)
            val reader = MessageReader(input, tls::decrypt)
            while (ended.get() == null) {
                val message = reader.next() ?: break
                lastReceivedMs = clock()
                synchronized(lock) { handle(message) }
            }
            // A phone that dislikes the certificate often just hangs up once it has seen it.
            end(if (stage == SessionStage.DISCOVERY || stage == SessionStage.SECURING) EndReason.IDENTITY_REJECTED else EndReason.LINK_LOST)
        } catch (_: SSLException) {
            end(if (stage <= SessionStage.DISCOVERY) EndReason.IDENTITY_REJECTED else EndReason.PROTOCOL)
        } catch (_: ProtocolException) {
            end(if (stage == SessionStage.SECURING) EndReason.IDENTITY_REJECTED else EndReason.PROTOCOL)
        } catch (_: java.io.IOException) {
            end(EndReason.LINK_LOST)
        } finally {
            worker.shutdownNow()
            runCatching { link.close() }
        }
        return ended.get() ?: EndReason.LINK_LOST
    }

    private fun end(reason: EndReason) { ended.compareAndSet(null, reason) }

    @Volatile private var stage = SessionStage.VERSION
        set(value) { field = value; listener.onStage(value) }

    private fun handle(message: AaMessage) {
        val video = videos[message.channel]
        when {
            message.type == CHANNEL_OPEN_REQUEST && (message.control || message.channel == Services.CONTROL) ->
                send(message.channel, CHANNEL_OPEN_RESPONSE, proto { int(1, OK) }, control = true)
                    .also { if (message.channel == Services.NAVIGATION) send(Services.NAVIGATION, NAVIGATION_START, ByteArray(0)) }
            message.channel == Services.CONTROL -> control(message)
            video != null -> {
                video.onMessage(message.type, message.payload)
                if (video.role == DisplayRole.MAIN && video.isSetUp && mainSetUpMs == 0L) mainSetUpMs = clock()
            }
            message.channel == Services.SENSOR && message.type == SENSOR_REQUEST -> {
                val sensor = ProtoMessage.parse(message.payload).int(1) ?: return
                sensors += sensor
                send(Services.SENSOR, SENSOR_RESPONSE, proto { int(1, OK) })
                sendSensor(sensor)
            }
            message.channel == Services.MAIN_INPUT || message.channel == Services.CLUSTER_INPUT ->
                if (message.type == KEY_BINDING_REQUEST) send(message.channel, KEY_BINDING_RESPONSE, proto { int(1, OK) })
            message.channel == Services.SYSTEM_AUDIO -> systemAudio(message)
            message.channel == Services.NAVIGATION -> {
                val next = NavigationReader.apply(navigation, message.type, message.payload)
                if (next != navigation) {
                    navigation = next
                    listener.onNavigation(next)
                }
            }
        }
    }

    private fun control(message: AaMessage) {
        when (message.type) {
            VERSION_RESPONSE -> {
                if (message.payload.size < 6) throw ProtocolException("short version response")
                val status = (message.payload[4].toInt() shl 8) or (message.payload[5].toInt() and 0xFF)
                if (status != OK || message.payload[1] != MAJOR) {
                    end(EndReason.VERSION_REFUSED)
                    return
                }
                stage = SessionStage.SECURING
                send(Services.CONTROL, HANDSHAKE, tls.handshake(null), encrypted = false)
            }
            HANDSHAKE -> {
                val answer = tls.handshake(message.payload)
                if (answer.isNotEmpty()) send(Services.CONTROL, HANDSHAKE, answer, encrypted = false)
                if (tls.isComplete && !secured) {
                    send(Services.CONTROL, AUTH_COMPLETE, proto { int(1, OK) }, encrypted = false)
                    secured = true
                    stage = SessionStage.DISCOVERY
                }
            }
            DISCOVERY_REQUEST -> {
                if (!secured) throw ProtocolException("discovery before the link was secured")
                send(Services.CONTROL, DISCOVERY_RESPONSE, Discovery.response(config))
                stage = SessionStage.READY
            }
            PING_REQUEST -> send(Services.CONTROL, PING_RESPONSE, proto { varint(1, ProtoMessage.parse(message.payload).long(1) ?: 0) })
            NAV_FOCUS_REQUEST -> send(Services.CONTROL, NAV_FOCUS, proto { int(1, NAV_FOCUS_PROJECTED) })
            AUDIO_FOCUS_REQUEST -> {
                // This receiver plays nothing itself, so the phone may always have the sound.
                val state = when (ProtoMessage.parse(message.payload).int(1)) {
                    2, 3 -> AUDIO_GAIN_TRANSIENT
                    4 -> AUDIO_LOSS
                    else -> AUDIO_GAIN
                }
                send(Services.CONTROL, AUDIO_FOCUS, proto { int(1, state) })
            }
            BYE_REQUEST -> {
                send(Services.CONTROL, BYE_RESPONSE, ByteArray(0))
                end(EndReason.PHONE_CLOSED)
            }
            BYE_RESPONSE -> end(EndReason.LOCAL)
        }
    }

    /** Interface beeps: acknowledged so the phone keeps going, and dropped. */
    private fun systemAudio(message: AaMessage) {
        when (message.type) {
            VideoChannel.SETUP -> send(message.channel, VideoChannel.CONFIG, proto { int(1, VideoChannel.CONFIG_READY); int(2, 1); int(3, 0) })
            VideoChannel.START -> audioSession = ProtoMessage.parse(message.payload).int(1) ?: 0
            VideoChannel.DATA, VideoChannel.CODEC_CONFIG ->
                send(message.channel, VideoChannel.ACK, proto { int(1, audioSession); int(2, 1) })
        }
    }

    private fun sendSensor(sensor: Int) {
        val body = when (sensor) {
            Discovery.SENSOR_NIGHT -> proto { message(10) { bool(1, night) } }
            Discovery.SENSOR_DRIVING_STATUS -> proto { message(13) { int(1, if (parked) UNRESTRICTED else FULLY_RESTRICTED) } }
            else -> return
        }
        send(Services.SENSOR, SENSOR_BATCH, body)
    }

    // --- from the app ---

    /** Light or dark, for displays offered with [ProjectionTheme.AUTO]. */
    fun setNight(value: Boolean) = post { night = value; if (Discovery.SENSOR_NIGHT in sensors) sendSensor(Discovery.SENSOR_NIGHT) }

    /** Anything but a known parked car is reported as driving, so the phone keeps its own limits. */
    fun setParked(value: Boolean) =
        post { parked = value; if (Discovery.SENSOR_DRIVING_STATUS in sensors) sendSensor(Discovery.SENSOR_DRIVING_STATUS) }

    /** Tells the phone whether [role]'s picture is on screen; it stops encoding one that is not. */
    fun setWanted(role: DisplayRole, wanted: Boolean) = post { channel(role)?.setWanted(wanted) }

    fun requestKeyFrame(role: DisplayRole) = post { channel(role)?.requestKeyFrame(clock()) }

    /** A touch on the main display, in its frame's pixels. The cluster takes none. */
    fun touch(action: TouchAction, x: Int, y: Int) = post {
        if (stage != SessionStage.READY) return@post
        send(Services.MAIN_INPUT, INPUT_REPORT, proto {
            varint(1, System.nanoTime() / 1_000)
            message(3) {
                message(1) { int(1, x); int(2, y); int(3, 0) }
                int(2, 0)
                int(3, action.code)
            }
        })
    }

    /** Says goodbye and ends the session; the link is closed even when the phone does not answer. */
    fun close() {
        if (ended.get() != null) { runCatching { link.close() }; return }
        val asked = post {
            if (secured) runCatching { send(Services.CONTROL, BYE_REQUEST, proto { int(1, BYE_USER) }) }
            end(EndReason.LOCAL)
            runCatching { link.close() }
        }
        if (!asked) { end(EndReason.LOCAL); runCatching { link.close() } }
    }

    private fun channel(role: DisplayRole) = videos.values.firstOrNull { it.role == role }

    private fun post(work: () -> Unit): Boolean = runCatching {
        worker.execute { runCatching { synchronized(lock, work) }.onFailure { linkFailed() } }
    }.isSuccess

    private fun tick() {
        runCatching {
            val now = clock()
            val quiet = now - lastReceivedMs
            if (quiet > DEAD_MS) { linkFailed(); return }
            synchronized(lock) {
                videos.values.forEach { it.tick(now) }
                if (stage == SessionStage.READY && quiet > PING_AFTER_MS) {
                    send(Services.CONTROL, PING_REQUEST, proto { varint(1, now) })
                }
                val cluster = channel(DisplayRole.CLUSTER)
                if (!refusalReported && cluster != null && !cluster.isSetUp && mainSetUpMs != 0L && now - mainSetUpMs > CLUSTER_WAIT_MS) {
                    refusalReported = true
                    listener.onClusterRefused()
                }
            }
        }.onFailure { linkFailed() }
    }

    private fun linkFailed() {
        end(EndReason.LINK_LOST)
        runCatching { link.close() }
    }

    /** Encoding and writing happen under [lock], so records leave in the order they were sealed. */
    private fun send(channel: Int, type: Int, payload: ByteArray, encrypted: Boolean = secured, control: Boolean = false) {
        synchronized(lock) {
            output.write(Frames.encode(AaMessage(channel, type, payload, control), if (encrypted) tls::encrypt else null))
            output.flush()
        }
    }

    enum class TouchAction(val code: Int) { DOWN(0), UP(1), MOVE(2) }

    companion object {
        private const val MAJOR: Byte = 1
        /** 1.7: from 1.6 on the phone sends the full navigation state instead of the next turn only. */
        private const val MINOR: Byte = 7

        const val VERSION_REQUEST = 1
        const val VERSION_RESPONSE = 2
        const val HANDSHAKE = 3
        const val AUTH_COMPLETE = 4
        const val DISCOVERY_REQUEST = 5
        const val DISCOVERY_RESPONSE = 6
        const val CHANNEL_OPEN_REQUEST = 7
        const val CHANNEL_OPEN_RESPONSE = 8
        const val PING_REQUEST = 11
        const val PING_RESPONSE = 12
        const val NAV_FOCUS_REQUEST = 13
        const val NAV_FOCUS = 14
        const val BYE_REQUEST = 15
        const val BYE_RESPONSE = 16
        const val AUDIO_FOCUS_REQUEST = 18
        const val AUDIO_FOCUS = 19

        const val SENSOR_REQUEST = 0x8001
        const val SENSOR_RESPONSE = 0x8002
        const val SENSOR_BATCH = 0x8003
        const val INPUT_REPORT = 0x8001
        const val KEY_BINDING_REQUEST = 0x8002
        const val KEY_BINDING_RESPONSE = 0x8003
        const val NAVIGATION_START = 0x8001

        private const val OK = 0
        private const val NAV_FOCUS_PROJECTED = 2
        private const val AUDIO_GAIN = 1
        private const val AUDIO_GAIN_TRANSIENT = 2
        private const val AUDIO_LOSS = 3
        private const val BYE_USER = 1
        private const val UNRESTRICTED = 0
        private const val FULLY_RESTRICTED = 31

        private const val TICK_MS = 250L
        private const val PING_AFTER_MS = 3_000L
        /** Longer than the phone takes to put up its first-run consent screens between messages. */
        private const val DEAD_MS = 15_000L
        private const val CLUSTER_WAIT_MS = 8_000L
    }
}
