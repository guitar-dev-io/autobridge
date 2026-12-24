package dev.autobridge.boxmode

import dev.autobridge.boxmode.wire.ProtoMessage
import dev.autobridge.boxmode.wire.ProtoWriter
import dev.autobridge.boxmode.wire.ProtocolException
import dev.autobridge.boxmode.wireless.CarNetwork
import dev.autobridge.boxmode.wireless.Endpoint
import dev.autobridge.boxmode.wireless.JoinResult
import dev.autobridge.boxmode.wireless.NotJoinedException
import dev.autobridge.boxmode.wireless.WifiSecurity
import dev.autobridge.boxmode.wireless.WirelessSetup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class WirelessSetupTest {
    private val sockets = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
        Socket(server.inetAddress, server.localPort).let { it to server.accept() }
    }
    private val car = sockets.second.apply { soTimeout = 5_000 }
    private val carInput = DataInputStream(car.getInputStream())
    private val setup = WirelessSetup(
        sockets.first.getInputStream(), sockets.first.getOutputStream(), "id-1", "Phone",
        WirelessSetup.Timing(firstMessageMs = 700, messageMs = 700, askAgainMs = 150, pingMs = 60, gapMs = 1)
    )
    private var asked: CarNetwork? = null

    private fun start(result: JoinResult = JoinResult.Joined("192.168.5.2", "192.168.5.1"), before: () -> Unit = {}): CompletableFuture<Endpoint> {
        val done = CompletableFuture<Endpoint>()
        thread(isDaemon = true) {
            runCatching { setup.run { asked = it; before(); result } }.fold(done::complete, done::completeExceptionally)
        }
        return done
    }

    @After fun close() {
        setup.close()
        car.close()
    }

    private fun send(id: Int, build: ProtoWriter.() -> Unit = {}) {
        val body = ProtoWriter().apply(build).toByteArray()
        car.getOutputStream().write(byteArrayOf((body.size ushr 8).toByte(), body.size.toByte(), 0, id.toByte()) + body)
    }

    private fun expect(id: Int): ProtoMessage {
        while (true) {
            val size = carInput.readUnsignedShort()
            val got = carInput.readUnsignedShort()
            val body = ByteArray(size).also(carInput::readFully)
            if (got == id) return ProtoMessage.parse(body)
            check(got == WirelessSetup.PING_REQUEST) { "expected $id, got $got" }
        }
    }

    private fun sendStart(host: String = "192.168.5.1", port: Int = 5288) = send(1) { string(1, host).int(2, port) }
    private fun sendNetwork(password: String = "secret-pass", mode: Int = 8) =
        send(3) { string(1, "CAR").string(2, password).string(3, "AA:BB:CC:00:11:22").int(4, mode) }

    private fun failure(done: CompletableFuture<Endpoint>): Throwable =
        runCatching { done.get(3, TimeUnit.SECONDS) }.exceptionOrNull().let { (it as ExecutionException).cause!! }

    @Test fun `versions, address, network, joined`() {
        val done = start()
        send(4) { int(1, 4).int(2, 2).int(3, 0) }
        val version = expect(5)
        assertEquals(listOf(4, 2, 0, 0), listOf(1, 2, 4, 5).map { version.int(it) })
        assertEquals("id-1", version.message(6)!!.string(1))
        sendStart()
        expect(2)
        sendNetwork()
        assertEquals("192.168.5.2", expect(7).string(1))
        assertEquals(0, expect(6).int(1))
        assertEquals(Endpoint("192.168.5.1", 5288), done.get(3, TimeUnit.SECONDS))
        assertEquals("aa:bb:cc:00:11:22", asked!!.bssid)
        assertEquals(WifiSecurity.WPA2, asked!!.security)
        assertFalse(asked.toString().contains("secret-pass"))
        // The link stays up and answers pings for as long as the session needs it.
        send(8) { long(1, 77) }
        assertEquals(77L, expect(9).long(1))
    }

    @Test fun `no version, network first, address from the gateway`() {
        val done = start()
        sendNetwork(mode = 32)
        sendStart(host = "0.0.0.0")
        assertEquals("192.168.5.1", done.get(3, TimeUnit.SECONDS).host)
        assertEquals(WifiSecurity.WPA3, asked!!.security)
    }

    @Test fun `asks again when the network does not come`() {
        val done = start()
        sendStart()
        expect(2)
        expect(2)
        sendNetwork()
        done.get(3, TimeUnit.SECONDS)
    }

    @Test fun `pings both ways while the user decides`() {
        val answer = CountDownLatch(1)
        val done = start(before = { answer.await() })
        sendStart(); expect(2); sendNetwork()
        send(8) { long(1, 5) }
        assertEquals(5L, expect(9).long(1))
        expect(WirelessSetup.PING_REQUEST)
        assertFalse(done.isDone)
        answer.countDown()
        expect(7)
        done.get(3, TimeUnit.SECONDS)
    }

    @Test fun `tells the car why the phone did not join`() {
        val done = start(JoinResult.WifiOff)
        sendStart(); expect(2); sendNetwork()
        assertEquals(-10, expect(6).int(1))
        assertEquals(JoinResult.WifiOff, (failure(done) as NotJoinedException).result)
    }

    @Test fun `refuses an open network without joining it`() {
        val done = start()
        sendStart(); expect(2); sendNetwork(password = "", mode = 1)
        assertEquals(-3, expect(6).int(1))
        assertTrue(failure(done) is ProtocolException)
        assertEquals(null, asked)
    }

    @Test fun `refuses a bad port`() {
        val done = start()
        sendStart(port = 70_000); expect(2); sendNetwork()
        assertEquals(-7, expect(6).int(1))
        assertTrue(failure(done) is ProtocolException)
    }

    @Test fun `silence ends it`() {
        assertTrue(failure(start()).message!!.contains("silent"))
    }

    @Test fun `a hang-up ends it at once`() {
        val done = start()
        car.close()
        assertTrue(failure(done) is IOException)
    }

    @Test fun `close ends it at once`() {
        val done = start()
        setup.close()
        assertTrue(failure(done) is IOException)
    }
}
