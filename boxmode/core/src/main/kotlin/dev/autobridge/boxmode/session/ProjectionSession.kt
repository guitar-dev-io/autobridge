package dev.autobridge.boxmode.session

import dev.autobridge.boxmode.input.CarTouch
import dev.autobridge.boxmode.input.TouchAction
import dev.autobridge.boxmode.input.TouchPoint
import dev.autobridge.boxmode.safety.VehicleSignals
import dev.autobridge.boxmode.wire.Codecs
import dev.autobridge.boxmode.wire.Focus
import dev.autobridge.boxmode.wire.FrameReader
import dev.autobridge.boxmode.wire.FrameWriter
import dev.autobridge.boxmode.wire.Ids
import dev.autobridge.boxmode.wire.ProtoMessage
import dev.autobridge.boxmode.wire.ProtoWriter
import dev.autobridge.boxmode.wire.ProtocolException
import dev.autobridge.boxmode.wire.Sensors
import dev.autobridge.boxmode.wire.WireMessage
import java.util.ArrayDeque
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException

/**
 * One connection to a head unit, phone side: version, TLS, discovery, then the video, audio, input
 * and sensor channels.
 *
 * The car always wins the screen. Nothing is sent unless the head unit has given projection the
 * video focus, and when it takes focus back, as for its reversing camera, the stream stops at once
 * and touches are dropped until it hands the screen over again.
 *
 * [Listener] is called on the reader thread and must not block, except [Listener.onEnded], which
 * comes exactly once from whichever thread ended the session.
 */
class ProjectionSession(
    private val transport: Transport,
    identity: PhoneIdentity,
    trust: HeadUnitTrust,
    private val phoneName: String,
    private val listener: Listener,
    private val log: (String) -> Unit = {}
) {
    interface Listener {
        fun onConnected(capabilities: HeadUnitCapabilities)

        /** Start drawing and encoding [mode], beginning with a key frame. */
        fun onVideoStart(mode: VideoMode)

        /** The car took its screen back: stop encoding. */
        fun onVideoStop()

        /** Frames were dropped; the stream resumes at the next key frame. */
        fun onKeyFrameNeeded()

        /** Points are in the visible screen's pixels. */
        fun onTouch(touch: CarTouch)
        fun onKey(keycode: Int, down: Boolean)
        fun onVehicle(signals: VehicleSignals)

        /** Whether the car lets media play now. Ask with [requestAudio]. */
        fun onAudio(playing: Boolean, sink: AudioSink)
        fun onEnded(reason: EndReason)
    }

    private class Outgoing(val priority: Int, val order: Long, val channel: Int, val control: Boolean, val encrypted: Boolean, val plain: ByteArray) :
        Comparable<Outgoing> {
        override fun compareTo(other: Outgoing) = compareValuesBy(this, other, { it.priority }, { it.order })
    }

    private class VideoFrame(val data: ByteArray, val timestampUs: Long, val key: Boolean)

    private val link = SecureLink(identity, trust)
    private val cipher = { link.takeIf { it.established } }
    private val reader = FrameReader(transport.input, cipher)
    private val writer = FrameWriter(transport.output, cipher)
    private val outbox = PriorityBlockingQueue<Outgoing>()
    private val order = AtomicLong()
    private val ended = AtomicBoolean()
    private val timer = ScheduledThreadPoolExecutor(1) { Thread(it, "box-timer").apply { isDaemon = true } }

    @Volatile private var lastInbound = System.nanoTime()
    @Volatile private var tlsStarted = false
    @Volatile private var authenticated = false
    @Volatile private var capabilities: HeadUnitCapabilities? = null

    /** Set once either side has said goodbye: the link dropping after that is the goodbye, not a fault. */
    @Volatile private var goodbye: EndReason? = null

    // Media state, guarded by mediaLock: encoder threads send while the reader handles acks and focus.
    private val mediaLock = Any()
    private val video = MediaStream { id, body -> send(capabilities!!.videoChannel!!, id, body, VIDEO) }
    private val audio = MediaStream { id, body -> send(capabilities!!.mediaAudio!!.channel, id, body, AUDIO) }
    private val waiting = ArrayDeque<VideoFrame>()
    private var mode: VideoMode? = null
    private var projected = false
    private var needKey = true
    private var codecConfig: ByteArray? = null
    private var mayPlay = false
    private var wantAudio = false

    // Reader thread only.
    private var takesInput = false
    private var signals = VehicleSignals()

    fun start() {
        daemon("box-writer", ::writeLoop)
        daemon("box-reader", ::readLoop)
        timer.schedule({ if (capabilities == null) end(EndReason.LinkLost("no answer from the head unit")) }, SETUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        timer.scheduleWithFixedDelay(::keepAlive, PING_MS, PING_MS, TimeUnit.MILLISECONDS)
    }

    /** Ends politely. Returns at once. */
    fun stop() {
        if (capabilities == null || ended.get()) return end(EndReason.Stopped)
        goodbye = EndReason.Stopped
        send(0, Ids.BYE_REQUEST, ProtoWriter().int(1, BYE_USER_SELECTION).toByteArray())
        // The car answers and hangs up; if it does not, we do.
        runCatching { timer.schedule({ end(EndReason.Stopped) }, 500, TimeUnit.MILLISECONDS) }
    }

    // --- Media out ----------------------------------------------------------------------------

    /** The encoder's parameter sets; sent again at every stream start. */
    fun sendCodecConfig(data: ByteArray) {
        synchronized(mediaLock) {
            codecConfig = data
            if (video.running) send(capabilities!!.videoChannel!!, Ids.MEDIA_CODEC_CONFIG, data, VIDEO)
        }
    }

    /** Queues one encoded frame (Annex B), or drops it if the car has the screen or is behind. */
    fun sendVideo(data: ByteArray, timestampUs: Long, key: Boolean) {
        val askForKey = synchronized(mediaLock) {
            if (!video.running || (needKey && !key)) return
            if (waiting.size >= MAX_WAITING) {
                // Old frames are worthless on a live screen: drop the backlog and start clean.
                waiting.clear()
                needKey = true
                if (!key) return@synchronized true
            }
            needKey = false
            waiting.add(VideoFrame(data, timestampUs, key))
            drainVideo()
            false
        }
        if (askForKey) listener.onKeyFrameNeeded()
    }

    /** Asks the car to let media play. The answer comes as [Listener.onAudio]. */
    fun requestAudio() {
        synchronized(mediaLock) {
            if (!audio.configured) return
            wantAudio = true
            send(0, Ids.AUDIO_FOCUS_REQUEST, ProtoWriter().int(1, Focus.AUDIO_REQUEST_GAIN).toByteArray())
        }
    }

    fun releaseAudio() {
        synchronized(mediaLock) {
            if (!wantAudio) return
            wantAudio = false
            audio.stop()
            send(0, Ids.AUDIO_FOCUS_REQUEST, ProtoWriter().int(1, Focus.AUDIO_REQUEST_RELEASE).toByteArray())
        }
    }

    /** Sends PCM in the sink's format. False when the car is not ready for more; the caller keeps the pace. */
    fun sendAudio(pcm: ByteArray, timestampUs: Long): Boolean = synchronized(mediaLock) {
        if (!audio.hasRoom) return false
        audio.data(pcm, timestampUs)
        true
    }

    private fun drainVideo() {
        while (video.hasRoom && waiting.isNotEmpty()) waiting.poll().let { video.data(it.data, it.timestampUs) }
    }

    // --- Threads ------------------------------------------------------------------------------

    private fun readLoop() {
        try {
            while (!ended.get()) {
                val message = reader.read()
                lastInbound = System.nanoTime()
                handle(message)
            }
        } catch (error: UntrustedHeadUnitException) {
            end(EndReason.HeadUnitNotTrusted(error.fingerprint))
        } catch (error: SSLException) {
            // During the handshake this is the head unit turning our certificate down.
            end(if (authenticated) EndReason.LinkLost("TLS: ${error.message}") else EndReason.AuthRefused(null))
        } catch (error: Exception) {
            // Many units just hang up on a certificate they do not accept. That must not look like
            // a bad cable, or we would keep knocking.
            val refused = tlsStarted && !authenticated && error !is ProtocolException
            end(if (refused) EndReason.AuthRefused(null) else EndReason.LinkLost(error.toString()))
        }
    }

    private fun writeLoop() {
        try {
            while (!ended.get()) {
                val next = outbox.poll(500, TimeUnit.MILLISECONDS) ?: continue
                writer.write(next.channel, next.control, next.encrypted, next.plain)
            }
        } catch (error: Exception) {
            // Give the reader a moment: it may be holding the car's reason for hanging up.
            runCatching { timer.schedule({ end(EndReason.LinkLost("write: $error")) }, 300, TimeUnit.MILLISECONDS) }
        }
    }

    private fun keepAlive() {
        if (capabilities == null) return
        if (System.nanoTime() - lastInbound > SILENCE_MS * 1_000_000) return end(EndReason.LinkLost("head unit silent"))
        send(0, Ids.PING_REQUEST, ProtoWriter().long(1, System.nanoTime() / 1000).toByteArray())
    }

    private fun daemon(name: String, body: () -> Unit) = Thread(body, name).apply { isDaemon = true }.start()

    private fun send(channel: Int, id: Int, body: ByteArray, priority: Int = CONTROL, control: Boolean = false) {
        // Everything after the handshake is encrypted, and nothing but the handshake is sent before it.
        val encrypted = id != Ids.VERSION_RESPONSE && id != Ids.TLS || channel != 0
        val plain = ByteArray(2 + body.size)
        plain[0] = (id ushr 8).toByte()
        plain[1] = id.toByte()
        body.copyInto(plain, 2)
        outbox.add(Outgoing(priority, order.getAndIncrement(), channel, control, encrypted, plain))
    }

    private fun end(reason: EndReason) {
        if (!ended.compareAndSet(false, true)) return
        val real = goodbye ?: reason
        log("session ended: $real")
        timer.shutdownNow()
        synchronized(mediaLock) { waiting.clear() }
        transport.close()
        listener.onEnded(real)
    }

    // --- Messages in --------------------------------------------------------------------------

    private fun handle(message: WireMessage) {
        if (authenticated && !message.encrypted) return log("ignored a clear message after TLS: $message")
        val caps = capabilities
        try {
            when {
                message.channel == 0 -> control(message)
                caps == null -> log("ignored before discovery: $message")
                message.control -> channelControl(message, caps)
                message.channel == caps.videoChannel -> videoMessage(message, caps)
                message.channel == caps.mediaAudio?.channel -> audioMessage(message, caps.mediaAudio)
                message.channel == caps.inputChannel -> if (message.id == Ids.INPUT_REPORT) inputReport(message.proto(), caps)
                message.channel == caps.sensorChannel -> if (message.id == Ids.SENSOR_BATCH) sensorBatch(message.proto())
            }
        } catch (error: ProtocolException) {
            // The framing is intact, so one unreadable message is not worth the connection.
            log("dropped unreadable message $message: ${error.message}")
        }
    }

    private fun control(message: WireMessage) {
        when (message.id) {
            Ids.VERSION_REQUEST -> {
                val minor = if (message.body.size >= 4) message.body[3].toInt() and 0xFF else 0
                send(0, Ids.VERSION_RESPONSE, byteArrayOf(0, 1, 0, minOf(minor, 7).toByte(), 0, 0))
            }
            Ids.TLS -> {
                if (link.established) return
                tlsStarted = true
                val reply = link.handshake(message.body)
                if (reply.isNotEmpty()) send(0, Ids.TLS, reply)
            }
            Ids.AUTH_COMPLETE -> {
                val status = message.proto().int(1) ?: 0
                if (status != 0) return end(EndReason.AuthRefused(status))
                if (!link.established || authenticated) return
                authenticated = true
                send(0, Ids.DISCOVERY_REQUEST, ProtoWriter().string(4, "AutoBridge Box").string(5, phoneName).toByteArray())
            }
            Ids.DISCOVERY_RESPONSE -> if (authenticated && capabilities == null) discovered(HeadUnitCapabilities.parse(message.proto()))
            Ids.PING_REQUEST -> message.proto().long(1)?.let {
                if (authenticated) send(0, Ids.PING_RESPONSE, ProtoWriter().long(1, it).toByteArray())
            }
            Ids.BYE_REQUEST -> {
                if (!authenticated) return
                goodbye = EndReason.HeadUnitSaidBye
                send(0, Ids.BYE_RESPONSE, ByteArray(0))
                timer.schedule({ end(EndReason.HeadUnitSaidBye) }, 100, TimeUnit.MILLISECONDS)
            }
            Ids.BYE_RESPONSE -> end(EndReason.Stopped)
            Ids.AUDIO_FOCUS -> audioFocus(message.proto().int(1) ?: 0)
        }
    }

    private fun discovered(caps: HeadUnitCapabilities) {
        log("discovered $caps")
        if (caps.videoChannel == null || caps.chooseMode(emptyList()) == null) {
            return end(EndReason.Unsupported("the head unit offers no H.264 video"))
        }
        capabilities = caps
        listener.onConnected(caps)
        // Sensors first, so the safety gate can know the car's state before anything is drawn.
        listOfNotNull(caps.sensorChannel, caps.inputChannel, caps.videoChannel, caps.mediaAudio?.channel).forEach { channel ->
            send(channel, Ids.CHANNEL_OPEN_REQUEST, ProtoWriter().int(1, 0).int(2, channel).toByteArray(), control = true)
        }
    }

    private fun channelControl(message: WireMessage, caps: HeadUnitCapabilities) {
        val channel = message.channel
        if (message.id == Ids.CHANNEL_CLOSE && channel == caps.videoChannel) return end(EndReason.LinkLost("video channel closed"))
        if (message.id != Ids.CHANNEL_OPEN_RESPONSE) return
        val status = message.proto().int(1) ?: 0
        if (status != 0) {
            log("channel $channel refused: $status")
            if (channel == caps.videoChannel) end(EndReason.Unsupported("the head unit refused the video channel ($status)"))
            return
        }
        when (channel) {
            caps.videoChannel -> send(channel, Ids.MEDIA_SETUP, ProtoWriter().int(1, Codecs.H264).toByteArray())
            caps.mediaAudio?.channel -> send(channel, Ids.MEDIA_SETUP, ProtoWriter().int(1, Codecs.PCM).toByteArray())
            caps.inputChannel -> {
                val keys = BOUND_KEYS.filter { it in caps.keycodes }
                send(channel, Ids.KEY_BINDING_REQUEST, ProtoWriter().packedInts(1, keys).toByteArray())
            }
            caps.sensorChannel -> WANTED_SENSORS.filter { it in caps.sensors }.forEach {
                send(channel, Ids.SENSOR_REQUEST, ProtoWriter().int(1, it).long(2, 0).toByteArray())
            }
        }
    }

    private fun videoMessage(message: WireMessage, caps: HeadUnitCapabilities) {
        when (message.id) {
            Ids.MEDIA_CONFIG -> {
                val config = message.proto()
                synchronized(mediaLock) {
                    if (video.configured) return
                    video.configure(config.int(2) ?: 1)
                    mode = caps.chooseMode(config.ints(3))
                }
                send(message.channel, Ids.VIDEO_FOCUS_REQUEST, ProtoWriter().int(2, Focus.VIDEO_PROJECTED).int(3, 0).toByteArray())
                updateVideo()
            }
            Ids.VIDEO_FOCUS -> {
                val focus = message.proto().int(1)
                synchronized(mediaLock) { projected = focus == Focus.VIDEO_PROJECTED || focus == Focus.VIDEO_PROJECTED_NO_INPUT }
                takesInput = focus == Focus.VIDEO_PROJECTED
                if (!takesInput) listener.onTouch(CarTouch(TouchAction.CANCEL, emptyList()))
                updateVideo()
            }
            Ids.MEDIA_ACK -> synchronized(mediaLock) {
                video.onAck(message.proto())
                drainVideo()
            }
        }
    }

    /** Starts or stops the stream to match the focus. */
    private fun updateVideo() {
        val change = synchronized(mediaLock) {
            val chosen = mode ?: return
            when {
                projected && !video.running -> {
                    video.start(chosen.index)
                    needKey = true
                    codecConfig?.let { send(capabilities!!.videoChannel!!, Ids.MEDIA_CODEC_CONFIG, it, VIDEO) }
                    chosen
                }
                !projected && video.running -> {
                    waiting.clear()
                    video.stop()
                    null
                }
                else -> return
            }
        }
        if (change != null) listener.onVideoStart(change) else listener.onVideoStop()
    }

    private fun audioMessage(message: WireMessage, sink: AudioSink) {
        when (message.id) {
            Ids.MEDIA_CONFIG -> synchronized(mediaLock) { audio.configure(message.proto().int(2) ?: 1) }
            Ids.MEDIA_ACK -> synchronized(mediaLock) { audio.onAck(message.proto()) }
            else -> log("audio ${sink.channel}: ignored $message")
        }
    }

    private fun audioFocus(state: Int) {
        val sink = capabilities?.mediaAudio ?: return
        val playing = synchronized(mediaLock) {
            mayPlay = state in Focus.AUDIO_MAY_PLAY
            if (mayPlay && wantAudio) audio.start(0) else audio.stop()
            audio.running
        }
        listener.onAudio(playing, sink)
    }

    private fun inputReport(report: ProtoMessage, caps: HeadUnitCapabilities) {
        if (!takesInput) return
        report.message(4)?.messages(1)?.forEach { key -> key.int(1)?.let { listener.onKey(it, key.bool(2) ?: false) } }
        val touch = report.message(3) ?: return
        val shown = synchronized(mediaLock) { mode } ?: return
        val action = when (touch.int(3) ?: 0) {
            0, 5 -> TouchAction.DOWN
            1, 6 -> TouchAction.UP
            2 -> TouchAction.MOVE
            else -> return
        }
        val points = touch.messages(1).map { TouchPoint(it.int(3) ?: 0, it.int(1) ?: 0, it.int(2) ?: 0) }.map { caps.toScreen(it, shown) }
        listener.onTouch(CarTouch(action, points, touch.int(2) ?: 0))
    }

    private fun sensorBatch(batch: ProtoMessage) {
        val before = signals
        batch.messages(Sensors.DRIVING_STATUS).lastOrNull()?.let { signals = signals.copy(restrictions = it.int(1) ?: 0) }
        batch.messages(Sensors.SPEED).lastOrNull()?.let { signals = signals.copy(speedMetersPerSecond = (it.int(1) ?: 0) / 1000f) }
        batch.messages(Sensors.PARKING_BRAKE).lastOrNull()?.let { signals = signals.copy(parkingBrake = it.bool(1) ?: false) }
        batch.messages(Sensors.GEAR).lastOrNull()?.let { signals = signals.copy(inPark = it.int(1) == Sensors.GEAR_PARK) }
        batch.messages(Sensors.NIGHT).lastOrNull()?.let { signals = signals.copy(night = it.bool(1) ?: false) }
        if (signals != before) listener.onVehicle(signals)
    }

    companion object {
        const val KEY_HOME = 3
        const val KEY_BACK = 4

        private const val CONTROL = 0
        private const val AUDIO = 1
        private const val VIDEO = 2
        private const val BYE_USER_SELECTION = 1
        private const val SETUP_TIMEOUT_MS = 15_000L
        private const val PING_MS = 2_000L

        /** Long enough for a wireless unit that leaves the channel to scan. */
        private const val SILENCE_MS = 20_000L

        /** Encoded frames held back while the car is behind, about 0.1 s at 30 fps. */
        private const val MAX_WAITING = 4
        private val BOUND_KEYS = listOf(KEY_HOME, KEY_BACK)
        private val WANTED_SENSORS = listOf(Sensors.DRIVING_STATUS, Sensors.GEAR, Sensors.PARKING_BRAKE, Sensors.SPEED, Sensors.NIGHT)
    }
}
