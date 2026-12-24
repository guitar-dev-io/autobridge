package dev.autobridge.boxmode.poc

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.autobridge.boxmode.input.CarTouch
import dev.autobridge.boxmode.safety.VehicleSignals
import dev.autobridge.boxmode.session.AudioSink
import dev.autobridge.boxmode.session.EndReason
import dev.autobridge.boxmode.session.HeadUnitCapabilities
import dev.autobridge.boxmode.session.ProjectionSession
import dev.autobridge.boxmode.session.SocketTransport
import dev.autobridge.boxmode.session.VideoMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Wireless on a real Android Wi-Fi stack: joining the car's network and projecting over it. Needs
 * tools/fake_wireless_car.py on the emulator's host, and is skipped without `-e car true`.
 *
 * The Bluetooth link is a TCP socket to that script, as emulators have no Bluetooth to a car. So
 * this covers everything in [WirelessLink] except [CarBluetooth].
 */
@RunWith(AndroidJUnit4::class)
class WirelessLinkTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun link(port: Int): WirelessLink<SocketTransport> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("car") == "true")
        return WirelessLink(context, openBluetooth = { SocketTransport(Socket("127.0.0.1", port)) }, connectBluetooth = {})
    }

    @Test fun projectsOverTheCarsWifi() {
        val events = LinkedBlockingQueue<Any>()
        val transport = link(SETUP_PORT).open()
        assertTrue(transport.name, transport.name.startsWith("wireless"))
        val session = ProjectionSession(transport, Identity.load(), { true }, "Test", object : ProjectionSession.Listener {
            override fun onConnected(capabilities: HeadUnitCapabilities) { events.add(capabilities) }
            override fun onVideoStart(mode: VideoMode) { events.add(mode) }
            override fun onEnded(reason: EndReason) { events.add(reason) }
            override fun onVideoStop() = Unit
            override fun onKeyFrameNeeded() = Unit
            override fun onTouch(touch: CarTouch) = Unit
            override fun onKey(keycode: Int, down: Boolean) = Unit
            override fun onVehicle(signals: VehicleSignals) = Unit
            override fun onAudio(playing: Boolean, sink: AudioSink) = Unit
        })
        session.start()
        assertTrue(events.poll(30, TimeUnit.SECONDS) is HeadUnitCapabilities)
        assertTrue(events.poll(30, TimeUnit.SECONDS) is VideoMode)
        session.stop()
        assertEquals(EndReason.Stopped, events.poll(10, TimeUnit.SECONDS))
    }

    @Test fun aWrongPasswordEndsWithSomethingTheUserCanActOn() {
        val error = runCatching { link(WRONG_PASSWORD_PORT).open() }.exceptionOrNull()
        assertEquals(LinkStatus.WifiNotJoined, (error as LinkUnavailable).status)
    }

    @Test fun losingTheCarsWifiEndsTheConnection() {
        val transport = link(SETUP_PORT).open()
        val ended = CompletableFuture.supplyAsync {
            // Nothing is sent, so only the network going away can end this read.
            runCatching { while (transport.input.read() >= 0) Unit }
        }
        try {
            shell("svc wifi disable")
            ended.get(10, TimeUnit.SECONDS)
            val error = runCatching { link(SETUP_PORT).open() }.exceptionOrNull()
            assertEquals(LinkStatus.WifiOff, (error as LinkUnavailable).status)
        } finally {
            shell("svc wifi enable")
        }
    }

    @Test fun cancelInterruptsTheWaitForTheUser() {
        val link = link(WRONG_PASSWORD_PORT)
        val opening = CompletableFuture.supplyAsync { runCatching { link.open() } }
        Thread.sleep(2_000)
        link.cancel()
        assertTrue(opening.get(3, TimeUnit.SECONDS).isFailure)
    }

    private fun shell(command: String) =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).close()

    private companion object {
        const val SETUP_PORT = 5290
        const val WRONG_PASSWORD_PORT = 5291
    }
}
