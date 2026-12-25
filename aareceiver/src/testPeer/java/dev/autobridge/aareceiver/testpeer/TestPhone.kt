package dev.autobridge.aareceiver.testpeer

import dev.autobridge.aareceiver.AaMessage
import dev.autobridge.aareceiver.Frames
import dev.autobridge.aareceiver.MessageReader
import dev.autobridge.aareceiver.ProtoMessage
import dev.autobridge.aareceiver.TlsLink
import dev.autobridge.aareceiver.proto
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext

/**
 * A TEST PEER, not Android Auto. It speaks the phone's side of the link well enough to run a whole
 * receiver session over a real socket with real TLS. What passes against it shows the receiver
 * follows the protocol as described; it does not show that Google's app accepts the receiver, and
 * the pictures it sends are the test's own, not Google Maps.
 */
class TestPhone(
    private val ssl: SSLContext,
    private val opensCluster: Boolean = true,
    private val video: VideoSource,
) : Closeable {
    /** Supplies one encoder run: parameter sets first, then access units until [Sink.send] says stop. */
    fun interface VideoSource { fun stream(cluster: Boolean, width: Int, height: Int, sink: Sink) }

    interface Sink {
        fun config(parameterSets: ByteArray)
        /** Waits for the receiver's acknowledgements; false once this run is over. */
        fun send(unit: ByteArray): Boolean
    }

    class Offer(val id: Int, val displayId: Int, val displayType: Int, val width: Int, val height: Int, val theme: Int)

    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort

    val connections = java.util.concurrent.atomic.AtomicInteger()
    val offers = CopyOnWriteArrayList<Offer>()
    /** Every input service: display id to whether it has a touchscreen. */
    val inputs = CopyOnWriteArrayList<Pair<Int, Boolean>>()
    /** "cluster:start", "main:stop"... in order, across connections. */
    val events = CopyOnWriteArrayList<String>()
    val touches = CopyOnWriteArrayList<Triple<Int, Int, Int>>()
    val night = CopyOnWriteArrayList<Boolean>()
    val driving = CopyOnWriteArrayList<Int>()
    @Volatile private var current: Connection? = null

    private val acceptor = Thread {
        while (!server.isClosed) {
            val socket = runCatching { server.accept() }.getOrNull() ?: break
            connections.incrementAndGet()
            Connection(socket).also { current = it }.run()
        }
    }.apply { isDaemon = true; name = "TestPhone"; start() }

    /** Cuts the link without a goodbye, as a lost Wi-Fi or an app crash does. */
    fun dropLink() { current?.socket?.close() }
    fun sayBye() { current?.send(0, 15, proto { int(1, 1) }) }
    fun navigation(type: Int, payload: ByteArray) { current?.let { it.send(it.navigation, type, payload) } }

    override fun close() {
        server.close()
        dropLink()
        acceptor.join(2_000)
    }

    private inner class Connection(val socket: Socket) {
        private val out = socket.getOutputStream()
        private val tls = TlsLink(ssl, client = false)
        private var secured = false
        var navigation = 0
        private val channels = HashMap<Int, Run>()
        private var session = 0

        fun run() {
            runCatching {
                socket.tcpNoDelay = true
                val reader = MessageReader(socket.getInputStream(), tls::decrypt)
                while (true) handle(reader.next() ?: break)
            }.onFailure { events += "error:${it.javaClass.simpleName}" }
            channels.values.forEach { it.stop() }
            runCatching { socket.close() }
        }

        @Synchronized
        fun send(channel: Int, type: Int, payload: ByteArray, control: Boolean = false) {
            runCatching {
                out.write(Frames.encode(AaMessage(channel, type, payload, control), if (secured) tls::encrypt else null))
                out.flush()
            }
        }

        private fun handle(message: AaMessage) {
            val video = channels[message.channel]
            when {
                message.channel == 0 -> control(message)
                message.type == 8 && message.control -> opened(message.channel)
                video != null -> video.onMessage(message)
                message.type == 0x8003 -> ProtoMessage.parse(message.payload).let { batch ->
                    batch.message(10)?.let { night += it.int(1) == 1 }
                    batch.message(13)?.let { driving += it.int(1) ?: -1 }
                }
                message.type == 0x8001 && message.payload.isNotEmpty() -> ProtoMessage.parse(message.payload).message(3)?.let { touch ->
                    val at = touch.messages(1).first()
                    touches += Triple(touch.int(3) ?: 0, at.int(1) ?: -1, at.int(2) ?: -1)
                }
            }
        }

        private fun control(message: AaMessage) {
            when (message.type) {
                1 -> send(0, 2, byteArrayOf(0, 1, 0, 7, 0, 0))
                3 -> {
                    val answer = tls.handshake(message.payload)
                    if (answer.isNotEmpty()) send(0, 3, answer)
                }
                4 -> {
                    secured = true
                    send(0, 5, proto { string(5, "Test peer") })
                }
                6 -> discovered(ProtoMessage.parse(message.payload))
                11 -> send(0, 12, message.payload)
                15 -> { events += "bye"; send(0, 16, ByteArray(0)) }
            }
        }

        private fun discovered(response: ProtoMessage) {
            offers.clear()
            inputs.clear()
            for (service in response.messages(1)) {
                val id = service.int(1)!!
                service.message(3)?.takeIf { it.int(1) == 3 }?.let { sink ->
                    val spec = sink.message(4)!!
                    val (width, height) = SIZES.getValue(spec.int(1)!!)
                    offers += Offer(id, sink.int(6) ?: 0, sink.int(7) ?: 0, width, height, spec.message(11)?.int(4) ?: 0)
                }
                service.message(4)?.let { inputs += (it.int(5) ?: 0) to it.messages(2).isNotEmpty() }
                if (service.message(8) != null) navigation = id
                if (service.message(2) != null) open(id)
            }
            offers.filter { it.displayType == 0 || opensCluster }.forEach { offer ->
                channels[offer.id] = Run(offer)
                open(offer.id)
            }
            open(navigation)
        }

        private fun open(id: Int) = send(id, 7, proto { varint(1, 0); int(2, id) }, control = true)

        private fun opened(id: Int) {
            channels[id]?.let { send(id, 0x8000, proto { int(1, 3) }) }
            if (id == 1) for (sensor in listOf(13, 10)) send(id, 0x8001, proto { int(1, sensor); int(2, 0) })
        }

        private inner class Run(val offer: Offer) {
            private val name = if (offer.displayType == 1) "cluster" else "main"
            private var worker: Thread? = null
            @Volatile private var live = false
            private var window = Semaphore(0)

            fun onMessage(message: AaMessage) {
                val body = ProtoMessage.parse(message.payload)
                when (message.type) {
                    0x8003 -> window = Semaphore(body.int(2) ?: 1)
                    0x8004 -> window.release(body.int(2) ?: 1)
                    0x8008 -> if (body.int(1) == 1) start() else {
                        val was = live
                        stop()
                        if (was) { send(offer.id, 0x8002, ByteArray(0)); events += "$name:stop" }
                    }
                }
            }

            private fun start() {
                if (live) return
                live = true
                val id = ++session
                events += "$name:start"
                send(offer.id, 0x8001, proto { int(1, id); int(2, 0) })
                worker = Thread({
                    video.stream(offer.displayType == 1, offer.width, offer.height, object : Sink {
                        override fun config(parameterSets: ByteArray) { if (acquire()) send(offer.id, 1, parameterSets) }
                        override fun send(unit: ByteArray): Boolean {
                            if (!acquire()) return false
                            send(offer.id, 0, ByteArray(8) + unit)
                            return live
                        }
                    })
                }, "TestPhone-$name").apply { isDaemon = true; start() }
            }

            private fun acquire(): Boolean {
                while (live) if (window.tryAcquire(50, TimeUnit.MILLISECONDS)) return live
                return false
            }

            fun stop() { live = false; worker?.join(3_000); worker = null }
        }
    }

    companion object {
        private val SIZES = mapOf(1 to (800 to 480), 2 to (1280 to 720), 3 to (1920 to 1080), 6 to (720 to 1280), 7 to (1080 to 1920))
        fun route(turn: Int, road: String): ByteArray = proto { message(1) { message(1) { int(1, turn) }; message(2) { string(1, road) } } }
        fun position(meters: Int, value: String, unit: Int, arrival: String): ByteArray = proto {
            message(1) { message(1) { int(1, meters); string(2, value); int(3, unit) }; varint(2, 30) }
            message(2) { string(2, arrival); varint(3, 600) }
        }
    }
}
