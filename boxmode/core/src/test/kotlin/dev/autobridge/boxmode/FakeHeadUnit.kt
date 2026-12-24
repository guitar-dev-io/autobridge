package dev.autobridge.boxmode

import dev.autobridge.boxmode.session.PhoneIdentity
import dev.autobridge.boxmode.session.SocketTransport
import dev.autobridge.boxmode.wire.FrameReader
import dev.autobridge.boxmode.wire.FrameWriter
import dev.autobridge.boxmode.wire.Ids
import dev.autobridge.boxmode.wire.ProtoWriter
import dev.autobridge.boxmode.wire.RecordCipher
import dev.autobridge.boxmode.wire.WireMessage
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.X509TrustManager

/** Throwaway self-signed identities, made by the JDK's keytool for each test run. */
object TestIdentity {
    private val password = "test-only".toCharArray()

    fun store(name: String): KeyStore {
        val file = Files.createTempDirectory("box").resolve("$name.p12")
        val process = ProcessBuilder(
            "${System.getProperty("java.home")}/bin/keytool", "-genkeypair", "-alias", name, "-keyalg", "RSA", "-keysize", "2048",
            "-dname", "CN=$name", "-validity", "2", "-storetype", "PKCS12", "-keystore", "$file", "-storepass", String(password)
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { output }
        return KeyStore.getInstance("PKCS12").apply { Files.newInputStream(file).use { load(it, password) } }
    }

    val phone: PhoneIdentity by lazy {
        store("phone").let { PhoneIdentity(it.getKey("phone", password) as PrivateKey, it.getCertificate("phone") as X509Certificate) }
    }
    val carStore: KeyStore by lazy { store("car") }
    val car: X509Certificate get() = carStore.getCertificate("car") as X509Certificate

    fun carContext(): SSLContext = SSLContext.getInstance("TLS").apply {
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(carStore, password) }
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        init(keys.keyManagers, arrayOf(trustAll), null)
    }
}

/** The car's end of a loopback connection, scripted step by step from a test. */
class FakeHeadUnit : AutoCloseable {
    private val sockets: Pair<Socket, Socket> = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
        Socket(server.inetAddress, server.localPort).let { it to server.accept() }
    }
    val phoneSide = SocketTransport(sockets.first)
    private val socket = sockets.second

    private val engine = TestIdentity.carContext().createSSLEngine().apply {
        useClientMode = true
        enabledProtocols = arrayOf("TLSv1.2")
    }
    private var secured = false
    private val cipher = object : RecordCipher {
        override fun seal(plain: ByteArray, offset: Int, length: Int): ByteArray {
            val out = ByteBuffer.allocate(engine.session.packetBufferSize)
            engine.wrap(ByteBuffer.wrap(plain, offset, length), out)
            return out.array().copyOf(out.position())
        }

        override fun open(record: ByteArray): ByteArray {
            val input = ByteBuffer.wrap(record)
            val out = ByteBuffer.allocate(record.size + engine.session.applicationBufferSize)
            while (input.hasRemaining()) engine.unwrap(input, out)
            return out.array().copyOf(out.position())
        }
    }
    private val reader = FrameReader(socket.getInputStream()) { cipher.takeIf { secured } }
    private val writer = FrameWriter(socket.getOutputStream()) { cipher.takeIf { secured } }

    init { socket.soTimeout = 5_000 }

    fun send(channel: Int, id: Int, body: ByteArray = ByteArray(0), encrypted: Boolean = true, control: Boolean = false) =
        writer.write(channel, control, encrypted, byteArrayOf((id ushr 8).toByte(), id.toByte()) + body)

    fun send(channel: Int, id: Int, control: Boolean = false, build: ProtoWriter.() -> Unit) =
        send(channel, id, ProtoWriter().apply(build).toByteArray(), control = control)

    /** The next message that is [id] on [channel]; pings and other channels' messages are skipped. */
    fun expect(channel: Int, id: Int): WireMessage {
        while (true) reader.read().let { if (it.channel == channel && it.id == id) return it }
    }

    /** Everything the phone sends within [ms], for asserting that something does not come. */
    fun drain(ms: Int): List<WireMessage> {
        val seen = ArrayList<WireMessage>()
        socket.soTimeout = ms
        try { while (true) seen += reader.read() } catch (_: java.net.SocketTimeoutException) { }
        socket.soTimeout = 5_000
        return seen
    }

    fun version() {
        send(0, Ids.VERSION_REQUEST, byteArrayOf(0, 1, 0, 7), encrypted = false)
        expect(0, Ids.VERSION_RESPONSE)
    }

    fun tls() {
        var input = ByteBuffer.allocate(0)
        val app = ByteBuffer.allocate(engine.session.applicationBufferSize)
        engine.beginHandshake()
        var status = engine.handshakeStatus
        while (true) {
            when (status) {
                HandshakeStatus.NEED_TASK -> { while (true) (engine.delegatedTask ?: break).run(); status = engine.handshakeStatus }
                HandshakeStatus.NEED_WRAP -> {
                    val flight = ByteArrayOutputStream()
                    while (status == HandshakeStatus.NEED_WRAP) {
                        val out = ByteBuffer.allocate(engine.session.packetBufferSize)
                        status = engine.wrap(ByteBuffer.allocate(0), out).handshakeStatus
                        flight.write(out.array(), 0, out.position())
                    }
                    send(0, Ids.TLS, flight.toByteArray(), encrypted = false)
                }
                HandshakeStatus.NEED_UNWRAP -> {
                    if (!input.hasRemaining()) input = ByteBuffer.wrap(expect(0, Ids.TLS).body)
                    status = engine.unwrap(input, app).handshakeStatus
                }
                else -> break
            }
        }
        secured = true
    }

    fun auth(status: Int = 0) = send(0, Ids.AUTH_COMPLETE, ProtoWriter().int(1, status).toByteArray(), encrypted = false)

    /** Through discovery and channel setup, up to but not including video focus. */
    fun connect(maxUnacked: Int = 2) {
        version(); tls(); auth()
        expect(0, Ids.DISCOVERY_REQUEST)
        send(0, Ids.DISCOVERY_RESPONSE, discovery)
        for (channel in listOf(SENSOR, INPUT, VIDEO, AUDIO)) {
            expect(channel, Ids.CHANNEL_OPEN_REQUEST)
            send(channel, Ids.CHANNEL_OPEN_RESPONSE, control = true) { int(1, 0) }
        }
        val wanted = setOf(VIDEO, AUDIO)
        val setups = HashSet<Int>()
        while (setups != wanted) reader.read().let { if (it.id == Ids.MEDIA_SETUP && it.channel in wanted) setups += it.channel }
        for (channel in wanted) send(channel, Ids.MEDIA_CONFIG) { int(1, 2).int(2, maxUnacked).int(3, 0) }
    }

    fun videoFocus(state: Int) = send(VIDEO, Ids.VIDEO_FOCUS) { int(1, state).int(2, 0) }

    override fun close() = socket.close()

    companion object {
        const val VIDEO = 3
        const val AUDIO = 4
        const val INPUT = 5
        const val SENSOR = 6

        val discovery: ByteArray = ProtoWriter()
            .message(1) { int(1, SENSOR).message(2) { for (type in listOf(3, 7, 8, 10, 13)) message(1) { int(1, type) } } }
            .message(1) { int(1, VIDEO).message(3) { int(1, 3).message(4) { int(1, 2).int(2, 2).int(3, 80).int(4, 0).int(5, 160).int(10, 3) } } }
            .message(1) { int(1, 9).message(3) { int(1, 3).int(7, 1).message(4) { int(1, 1).int(5, 160) } } } // cluster
            .message(1) { int(1, AUDIO).message(3) { int(1, 1).int(2, 3).message(3) { int(1, 48000).int(2, 16).int(3, 2) } } }
            .message(1) { int(1, INPUT).message(4) { packedInts(1, listOf(3, 4, 84)).message(2) { int(1, 1200).int(2, 720) } } }
            .string(14, "Test Car").toByteArray()
    }
}

/** Blocks until the phone side reports something, in order. */
class Events<T> {
    private val queue = LinkedBlockingQueue<T>()
    fun add(event: T) { queue.add(event) }
    fun next(): T = checkNotNull(queue.poll(5, TimeUnit.SECONDS)) { "nothing happened" }
    fun nothing(ms: Long = 200) = check(queue.poll(ms, TimeUnit.MILLISECONDS) == null) { "unexpected event" }
}
