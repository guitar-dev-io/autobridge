package dev.autobridge.boxmode.wireless

import dev.autobridge.boxmode.wire.ProtoMessage
import dev.autobridge.boxmode.wire.ProtoWriter
import dev.autobridge.boxmode.wire.ProtocolException
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

enum class WifiSecurity { WPA2, WPA3 }

/** The car's own Wi-Fi network. [toString] leaves the password out, so it is safe to log. */
class CarNetwork(val ssid: String, val password: String, val bssid: String?, val security: WifiSecurity) {
    override fun toString() = "\"$ssid\" $security"
}

sealed interface JoinResult {
    /** On the network. [gateway] stands in for a head unit that did not say its own address. */
    class Joined(val address: String?, val gateway: String?) : JoinResult
    data object WifiOff : JoinResult

    /** Not found in time, or the user said no. Android does not tell the two apart. */
    data object NotJoined : JoinResult
}

/** Where the head unit waits for the projection connection. */
data class Endpoint(val host: String, val port: Int)

/** The phone did not get onto the car's network; [result] says why. */
class NotJoinedException(val result: JoinResult) : IOException("not on the car's Wi-Fi: $result")

/**
 * The Bluetooth half of a wireless connection. Over an RFCOMM link the head unit names its Wi-Fi
 * network and the address it listens on; the phone joins and says so.
 *
 * Message layout: body size (2, big endian), id (2), protobuf body.
 *
 * [phoneId] is a random id of this installation. Head units use it to tell phones apart.
 */
class WirelessSetup(
    private val input: InputStream,
    private val output: OutputStream,
    private val phoneId: String,
    private val phoneName: String,
    private val timing: Timing = Timing(),
    private val log: (String) -> Unit = {}
) {
    data class Timing(
        val firstMessageMs: Long = 12_000,
        val messageMs: Long = 15_000,
        val askAgainMs: Long = 3_000,
        val pingMs: Long = 1_000,
        /** Some head units parse one message per read, and lose the second of two sent together. */
        val gapMs: Long = 100
    )

    private class Message(val id: Int, val body: ByteArray) { fun proto() = ProtoMessage.parse(body) }

    /** Null marks the end of the link. */
    private class Event(val message: Message?)

    private val inbox = LinkedBlockingQueue<Event>()
    private val timer = ScheduledThreadPoolExecutor(1) { Thread(it, "box-wifi-ping").apply { isDaemon = true } }
    private var lastSent = 0L
    private var pinging = false

    @Volatile private var settled = false

    /**
     * Blocks until the phone is on the car's network and has told the car. [join] is called once
     * and may take as long as the user needs to answer Android's dialog; pings keep the link alive
     * meanwhile. Afterwards the link stays open, answering pings, until [close].
     */
    fun run(join: (CarNetwork) -> JoinResult): Endpoint {
        Thread(::readLoop, "box-wifi-setup").apply { isDaemon = true }.start()
        val (host, port, network) = negotiate()
        ping()
        log("joining $network")
        val joined = when (val result = join(network)) {
            is JoinResult.Joined -> result
            JoinResult.WifiOff -> refuse(result, PHONE_WIFI_OFF)
            JoinResult.NotJoined -> refuse(result, NETWORK_UNAVAILABLE)
        }
        val address = host ?: joined.gateway
        if (address == null) {
            sendQuietly(CONNECTION_STATUS, status(1, INVALID_HOST))
            throw IOException("the head unit gave no address")
        }
        // The car has what it needs already, and some hang up here, so losing these is not a failure.
        sendQuietly(START_RESPONSE, status(3, SUCCESS).apply { joined.address?.let { string(1, it) } })
        sendQuietly(CONNECTION_STATUS, status(1, SUCCESS))
        settled = true
        inbox.clear()
        return Endpoint(address, port)
    }

    /** Ends the setup or the kept link. Safe to call twice, from any thread. */
    fun close() {
        timer.shutdownNow()
        runCatching { input.close() }
        runCatching { output.close() }
        inbox.add(Event(null))
    }

    /** Collects address and network, which cars send in either order, asked for or not. */
    private fun negotiate(): Triple<String?, Int, CarNetwork> {
        var start: ProtoMessage? = null
        var network: CarNetwork? = null
        var deadline = now() + timing.firstMessageMs
        var askAt = Long.MAX_VALUE
        while (true) {
            if (start != null && network != null) {
                val port = start.int(2) ?: 0
                if (port !in 1..65535) {
                    sendQuietly(CONNECTION_STATUS, status(1, INVALID_HOST))
                    throw ProtocolException("bad port $port")
                }
                return Triple(start.string(1)?.trim()?.takeUnless { it.isEmpty() || it == "0.0.0.0" }, port, network)
            }
            val event = inbox.poll((minOf(deadline, askAt) - now()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            if (event == null) {
                if (now() >= deadline) throw IOException("the head unit went silent during wireless setup")
                send(INFO_REQUEST, ProtoWriter())
                askAt = now() + timing.askAgainMs
                continue
            }
            val message = event.message ?: throw IOException("the head unit closed the Bluetooth link")
            deadline = now() + timing.messageMs
            when (message.id) {
                VERSION_REQUEST -> {
                    val request = message.proto()
                    log("wireless setup version ${request.int(1)}.${request.int(2)}")
                    send(VERSION_RESPONSE, ProtoWriter().apply {
                        int(1, request.int(1) ?: 1).int(2, request.int(2) ?: 0).string(3, phoneId).int(4, SUCCESS)
                        request.int(3)?.let { int(5, it) } // the Wi-Fi bands it offers, accepted as they are
                        message(6) { string(1, phoneId).string(3, phoneName) }
                    })
                    // A head unit that speaks versions expects pings from here on.
                    ping()
                }
                START_REQUEST -> {
                    start = message.proto()
                    if (network == null) askAt = now()
                }
                INFO_RESPONSE -> {
                    network = network(message.proto())
                    askAt = Long.MAX_VALUE
                }
                REJECTION -> throw IOException("the head unit rejected this phone")
                else -> log("wireless setup: ignored message ${message.id}")
            }
        }
    }

    private fun network(info: ProtoMessage): CarNetwork {
        val ssid = info.string(1).orEmpty()
        val password = info.string(2).orEmpty()
        val mode = info.int(4) ?: 0
        val security = when (mode) {
            WPA3 -> WifiSecurity.WPA3
            // The mixed modes all take a WPA2 password, and 5 and unset are seen for plain WPA2.
            0, 4, 5, 8, 12, 40 -> WifiSecurity.WPA2
            else -> null
        }
        // Anyone in range could stand in for the car on an open network, so that is refused too.
        if (ssid.isEmpty() || password.isEmpty() || security == null) {
            sendQuietly(CONNECTION_STATUS, status(1, BAD_CREDENTIALS))
            throw ProtocolException("unusable car network (security $mode, password ${if (password.isEmpty()) "missing" else "given"})")
        }
        val bssid = info.string(3)?.trim()?.lowercase()?.takeIf { MAC.matches(it) && it != "00:00:00:00:00:00" }
        return CarNetwork(ssid, password, bssid, security)
    }

    private fun refuse(result: JoinResult, code: Int): Nothing {
        sendQuietly(CONNECTION_STATUS, status(1, code))
        throw NotJoinedException(result)
    }

    private fun readLoop() {
        val data = DataInputStream(input)
        try {
            while (true) {
                val size = data.readUnsignedShort()
                val id = data.readUnsignedShort()
                val body = ByteArray(size).also(data::readFully)
                // Answered here, so it works while join() waits for the user.
                if (id == PING_REQUEST) sendQuietly(PING_RESPONSE, body)
                else if (!settled) inbox.add(Event(Message(id, body)))
            }
        } catch (_: IOException) {
            timer.shutdownNow()
            inbox.add(Event(null))
        }
    }

    @Synchronized
    private fun ping() {
        if (pinging || timer.isShutdown) return
        pinging = true
        runCatching {
            timer.scheduleWithFixedDelay(
                { sendQuietly(PING_REQUEST, ProtoWriter().long(1, System.currentTimeMillis())) }, timing.pingMs, timing.pingMs, TimeUnit.MILLISECONDS
            )
        }
    }

    private fun status(field: Int, code: Int) = ProtoWriter().int(field, code)
    private fun send(id: Int, body: ProtoWriter) = send(id, body.toByteArray())

    @Synchronized
    private fun send(id: Int, body: ByteArray) {
        val wait = lastSent + timing.gapMs - now()
        if (lastSent != 0L && wait > 0) Thread.sleep(wait)
        val message = ByteArray(4 + body.size)
        message[0] = (body.size ushr 8).toByte()
        message[1] = body.size.toByte()
        message[2] = (id ushr 8).toByte()
        message[3] = id.toByte()
        body.copyInto(message, 4)
        output.write(message)
        output.flush()
        lastSent = now()
    }

    private fun sendQuietly(id: Int, body: ProtoWriter) = sendQuietly(id, body.toByteArray())
    private fun sendQuietly(id: Int, body: ByteArray) {
        try {
            send(id, body)
        } catch (error: IOException) {
            log("wireless setup: message $id not sent: ${error.message}")
        } catch (_: InterruptedException) {
            // close()
        }
    }

    private fun now() = System.nanoTime() / 1_000_000

    internal companion object {
        const val START_REQUEST = 1
        const val INFO_REQUEST = 2
        const val INFO_RESPONSE = 3
        const val VERSION_REQUEST = 4
        const val VERSION_RESPONSE = 5
        const val CONNECTION_STATUS = 6
        const val START_RESPONSE = 7
        const val PING_REQUEST = 8
        const val PING_RESPONSE = 9
        const val REJECTION = 10

        const val SUCCESS = 0
        const val BAD_CREDENTIALS = -3
        const val INVALID_HOST = -7
        const val PHONE_WIFI_OFF = -10
        const val NETWORK_UNAVAILABLE = -11

        private const val WPA3 = 32
        private val MAC = Regex("[0-9a-f]{2}(:[0-9a-f]{2}){5}")
    }
}
