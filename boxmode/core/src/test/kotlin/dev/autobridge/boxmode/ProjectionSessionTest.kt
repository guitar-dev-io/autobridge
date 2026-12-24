package dev.autobridge.boxmode

import dev.autobridge.boxmode.FakeHeadUnit.Companion.AUDIO
import dev.autobridge.boxmode.FakeHeadUnit.Companion.INPUT
import dev.autobridge.boxmode.FakeHeadUnit.Companion.SENSOR
import dev.autobridge.boxmode.FakeHeadUnit.Companion.VIDEO
import dev.autobridge.boxmode.input.CarTouch
import dev.autobridge.boxmode.input.TouchAction
import dev.autobridge.boxmode.input.TouchPoint
import dev.autobridge.boxmode.layout.BoxScreen
import dev.autobridge.boxmode.safety.BoxSafetyGate
import dev.autobridge.boxmode.safety.VehicleSignals
import dev.autobridge.boxmode.session.AudioSink
import dev.autobridge.boxmode.session.EndReason
import dev.autobridge.boxmode.session.HeadUnitCapabilities
import dev.autobridge.boxmode.session.HeadUnitTrust
import dev.autobridge.boxmode.session.ProjectionSession
import dev.autobridge.boxmode.session.VideoMode
import dev.autobridge.boxmode.session.fingerprint
import dev.autobridge.boxmode.wire.Ids
import dev.autobridge.boxmode.wire.ProtoMessage
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectionSessionTest {
    private val car = FakeHeadUnit()
    private val events = Events<Any>()
    private val vehicle = Events<VehicleSignals>()
    private var keyFramesAsked = 0

    private val listener = object : ProjectionSession.Listener {
        override fun onConnected(capabilities: HeadUnitCapabilities) = events.add(capabilities)
        override fun onVideoStart(mode: VideoMode) = events.add(mode)
        override fun onVideoStop() = events.add("video stop")
        override fun onKeyFrameNeeded() { keyFramesAsked++ }
        override fun onTouch(touch: CarTouch) = events.add(touch)
        override fun onKey(keycode: Int, down: Boolean) = events.add("key $keycode $down")
        override fun onVehicle(signals: VehicleSignals) = vehicle.add(signals)
        override fun onAudio(playing: Boolean, sink: AudioSink) = events.add("audio $playing")
        override fun onEnded(reason: EndReason) = events.add(reason)
    }

    private fun session(trust: HeadUnitTrust = HeadUnitTrust { it == TestIdentity.car.fingerprint() }) =
        ProjectionSession(car.phoneSide, TestIdentity.phone, trust, "Test phone", listener).also { it.start() }

    @After fun close() = car.close()

    private fun projecting(window: Int = 2): ProjectionSession {
        val session = session()
        car.connect(window)
        events.next()
        car.videoFocus(1)
        events.next()
        car.expect(VIDEO, Ids.MEDIA_START)
        return session
    }

    @Test fun `projects a frame once the car gives the screen`() {
        val session = session()
        car.connect()
        val caps = events.next() as HeadUnitCapabilities
        assertEquals("Test Car", caps.name)
        assertEquals(VIDEO, caps.videoChannel)
        events.nothing() // no focus, no video
        session.sendVideo(byteArrayOf(1), 1, true)
        assertTrue(car.drain(200).none { it.channel == VIDEO && it.id == Ids.MEDIA_DATA })

        car.videoFocus(1)
        assertEquals(BoxScreen(1200, 720, 160), (events.next() as VideoMode).visible)
        car.expect(VIDEO, Ids.MEDIA_START)
        session.sendCodecConfig(byteArrayOf(7))
        assertArrayEquals(byteArrayOf(7), car.expect(VIDEO, Ids.MEDIA_CODEC_CONFIG).body)
        session.sendVideo(byteArrayOf(9), 1, key = false) // cannot start on a delta frame
        session.sendVideo(byteArrayOf(5, 6), 0x0102, key = true)
        assertArrayEquals(byteArrayOf(0, 0, 0, 0, 0, 0, 1, 2, 5, 6), car.expect(VIDEO, Ids.MEDIA_DATA).body)
    }

    @Test fun `reverse camera stops the stream and touches, then a new stream starts`() {
        val session = projecting()
        session.sendCodecConfig(byteArrayOf(7))
        val first = 0
        car.videoFocus(2)
        assertEquals(CarTouch(TouchAction.CANCEL, emptyList()), events.next())
        assertEquals("video stop", events.next())
        car.expect(VIDEO, Ids.MEDIA_STOP)
        session.sendVideo(byteArrayOf(1), 1, true)
        car.send(INPUT, Ids.INPUT_REPORT) { message(3) { message(1) { int(1, 5).int(2, 5).int(3, 0) }.int(2, 0).int(3, 0) } }
        assertTrue(car.drain(200).none { it.channel == VIDEO })
        events.nothing()

        car.videoFocus(1)
        assertTrue(events.next() is VideoMode)
        assertNotEquals(first, ProtoMessage.parse(car.expect(VIDEO, Ids.MEDIA_START).body).int(1))
        assertArrayEquals(byteArrayOf(7), car.expect(VIDEO, Ids.MEDIA_CODEC_CONFIG).body)
        session.sendVideo(byteArrayOf(2), 1, key = false)
        session.sendVideo(byteArrayOf(3), 2, key = true)
        assertEquals(3, car.expect(VIDEO, Ids.MEDIA_DATA).body.last().toInt())
    }

    @Test fun `stays inside the ack window and drops a backlog to a key frame`() {
        val session = projecting(window = 2)
        repeat(6) { session.sendVideo(byteArrayOf(it.toByte()), it.toLong(), key = it == 0) } // 2 sent, 4 waiting
        assertEquals(listOf(0, 1), car.drain(200).filter { it.id == Ids.MEDIA_DATA && it.channel == VIDEO }.map { it.body.last().toInt() })
        session.sendVideo(byteArrayOf(6), 6, key = false)
        assertEquals(1, keyFramesAsked)
        session.sendVideo(byteArrayOf(7), 7, key = true)
        car.send(VIDEO, Ids.MEDIA_ACK) { int(1, 0).int(2, 1) }
        assertEquals(7, car.expect(VIDEO, Ids.MEDIA_DATA).body.last().toInt())
    }

    @Test fun `touch and keys arrive in screen pixels`() {
        projecting()
        car.send(INPUT, Ids.INPUT_REPORT) { message(3) { message(1) { int(1, 600).int(2, 360).int(3, 0) }.int(2, 0).int(3, 0) } }
        assertEquals(CarTouch(TouchAction.DOWN, listOf(TouchPoint(0, 600, 360))), events.next())
        car.send(INPUT, Ids.INPUT_REPORT) { message(4) { message(1) { int(1, 4).int(2, 1) } } }
        assertEquals("key 4 true", events.next())
    }

    @Test fun `sensors feed the safety gate`() {
        session()
        car.connect()
        car.send(SENSOR, Ids.SENSOR_BATCH) { message(13) { int(1, 0) }.message(8) { int(1, 101) } }
        assertTrue(BoxSafetyGate.isParked(vehicle.next()))
        car.send(SENSOR, Ids.SENSOR_BATCH) { message(13) { int(1, 31) } }
        assertTrue(!BoxSafetyGate.isParked(vehicle.next()))
    }

    @Test fun `audio waits for focus and stops when the car takes it`() {
        val session = projecting()
        assertTrue(!session.sendAudio(ByteArray(4), 0))
        session.requestAudio()
        car.expect(0, Ids.AUDIO_FOCUS_REQUEST)
        car.send(0, Ids.AUDIO_FOCUS) { int(1, 1) }
        assertEquals("audio true", events.next())
        car.expect(AUDIO, Ids.MEDIA_START)
        assertTrue(session.sendAudio(ByteArray(4), 0))
        car.expect(AUDIO, Ids.MEDIA_DATA)
        car.send(0, Ids.AUDIO_FOCUS) { int(1, 5) }
        assertEquals("audio false", events.next())
        car.expect(AUDIO, Ids.MEDIA_STOP)
        assertTrue(!session.sendAudio(ByteArray(4), 0))
    }

    @Test fun `a refused certificate is final`() {
        session()
        car.version(); car.tls(); car.auth(-3)
        assertEquals(EndReason.AuthRefused(-3), events.next())
    }

    @Test fun `hanging up during TLS counts as refusal`() {
        session()
        car.version()
        car.send(0, Ids.TLS, byteArrayOf(0x16, 3, 1), encrypted = false)
        Thread.sleep(100)
        car.close()
        assertEquals(EndReason.AuthRefused(null), events.next())
    }

    @Test fun `hanging up before TLS is only a lost link`() {
        session()
        car.version()
        car.close()
        assertTrue((events.next() as EndReason).retryable)
    }

    @Test fun `an unapproved head unit is reported with its fingerprint`() {
        session(trust = { false })
        car.version()
        runCatching { car.tls() }
        assertEquals(EndReason.HeadUnitNotTrusted(TestIdentity.car.fingerprint()), events.next())
    }

    @Test fun `clear messages after TLS are ignored`() {
        projecting()
        car.send(0, Ids.BYE_REQUEST, encrypted = false)
        events.nothing(300)
    }

    @Test fun `auth complete without TLS gets nowhere`() {
        session()
        car.version(); car.auth()
        assertTrue(car.drain(200).isEmpty())
        events.nothing()
    }

    @Test fun `a car that hangs up right after its goodbye is not a lost link`() {
        projecting()
        car.send(0, Ids.BYE_REQUEST) { int(1, 1) }
        car.close()
        assertEquals(EndReason.HeadUnitSaidBye, events.next())
    }

    @Test fun `both sides can say goodbye`() {
        projecting().stop()
        car.expect(0, Ids.BYE_REQUEST)
        car.send(0, Ids.BYE_RESPONSE)
        assertEquals(EndReason.Stopped, events.next())
    }
}
