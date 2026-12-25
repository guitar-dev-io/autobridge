package dev.autobridge.aareceiver

import dev.autobridge.aareceiver.testpeer.TestCertificates
import dev.autobridge.aareceiver.testpeer.TestPhone
import dev.autobridge.remotestream.H264Nal
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Whole sessions over a loopback socket with real TLS, against the test peer (not Android Auto). */
class ReceiverSessionTest {
    private val certificates = shared
    private var phone: TestPhone? = null

    private val units = CopyOnWriteArrayList<Pair<DisplayRole, ByteArray>>()
    private val routes = CopyOnWriteArrayList<NavigationInfo>()
    private val stages = CopyOnWriteArrayList<SessionStage>()
    private val refused = CountDownLatch(1)
    private val listener = object : ReceiverListener {
        override fun onStage(stage: SessionStage) { stages += stage }
        override fun onVideo(role: DisplayRole, unit: ByteArray) { units += role to unit }
        override fun onNavigation(info: NavigationInfo) { routes += info }
        override fun onClusterRefused() = refused.countDown()
    }

    /** NAL units of the right types with filler bodies: this level looks at types only. */
    private val filler = TestPhone.VideoSource { cluster, _, _, sink ->
        fun nal(type: Int, size: Int) = byteArrayOf(0, 0, 0, 1, type.toByte()) + ByteArray(size) { 0x55 }
        sink.config(nal(0x67, 12) + nal(0x68, 4))
        // Larger than one frame on purpose for the cluster, so fragmentation is on the path.
        if (sink.send(nal(0x65, if (cluster) 60_000 else 900))) while (sink.send(nal(0x41, 300))) Thread.sleep(5)
    }

    private fun phone(opensCluster: Boolean = true) =
        TestPhone(certificates.phoneContext(), opensCluster, video = filler).also { phone = it }

    private fun start(phone: TestPhone, pem: String = certificates.headUnitPem(), config: ReceiverConfig = ReceiverConfig()): Pair<ReceiverSession, FutureTask<EndReason>> {
        val socket = Socket("127.0.0.1", phone.port)
        val session = ReceiverSession(socket.getInputStream(), socket.getOutputStream(), socket, HeadUnitIdentity.fromPem(pem).sslContext(), config, listener)
        val result = FutureTask { session.run() }
        Thread(result).apply { isDaemon = true }.start()
        return session to result
    }

    private fun await(what: String, seconds: Int = 10, condition: () -> Boolean) {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (!condition()) {
            assertTrue("timed out waiting for $what; peer saw ${phone?.events}", System.nanoTime() < end)
            Thread.sleep(10)
        }
    }

    @After fun tearDown() { phone?.close() }

    @Test fun `both displays stream at once and the route arrives`() {
        val phone = phone()
        val (session, result) = start(phone)
        await("both pictures") { DisplayRole.entries.all { role -> units.count { it.first == role } > 20 } }
        assertEquals(SessionStage.entries, stages.distinct())
        assertEquals(listOf(0, 1), phone.offers.map { it.displayType })
        assertEquals(listOf(0, 1), phone.offers.map { it.displayId })
        val first = units.first { it.first == DisplayRole.CLUSTER }.second
        assertEquals("parameter sets, then the key frame", listOf(7, 8, 5), H264Nal.types(first))
        assertEquals("nothing lost in 60 kB of fragments", 60_005 + 17 + 9, first.size)

        phone.navigation(NavigationReader.STATE, TestPhone.route(7, "Sathon Rd"))
        phone.navigation(NavigationReader.POSITION, TestPhone.position(200, "200", 1, "10:30"))
        await("the route") { routes.lastOrNull()?.distanceText == "200 m" }
        assertEquals(Turn.LEFT, routes.last().turn)

        session.close()
        assertEquals(EndReason.LOCAL, result.get(5, TimeUnit.SECONDS))
    }

    @Test fun `cluster is offered without a touchscreen, main with one`() {
        val phone = phone()
        start(phone)
        await("discovery") { phone.inputs.size == 2 }
        assertEquals(listOf(0 to true, 1 to false), phone.inputs.toList())
    }

    @Test fun `hiding the cluster stops only its stream and showing it restarts at a key frame`() {
        val phone = phone()
        val (session, _) = start(phone)
        await("cluster picture") { units.any { it.first == DisplayRole.CLUSTER } }
        session.setWanted(DisplayRole.CLUSTER, false)
        await("cluster stop") { "cluster:stop" in phone.events }
        Thread.sleep(100)
        units.clear()
        await("main going on") { units.count { it.first == DisplayRole.MAIN } > 5 }
        assertTrue(units.none { it.first == DisplayRole.CLUSTER })
        session.setWanted(DisplayRole.CLUSTER, true)
        await("cluster again") { units.any { it.first == DisplayRole.CLUSTER } }
        assertTrue(H264Nal.isKeyFrame(units.first { it.first == DisplayRole.CLUSTER }.second))
        assertTrue("main:stop" !in phone.events)
    }

    @Test fun `night, driving status and touches reach the phone`() {
        val phone = phone()
        val (session, _) = start(phone)
        await("sensors") { phone.night.isNotEmpty() && phone.driving.isNotEmpty() }
        assertEquals("unknown is reported as driving", 31, phone.driving.first())
        session.setNight(true)
        session.setParked(true)
        session.touch(ReceiverSession.TouchAction.DOWN, 640, 360)
        session.touch(ReceiverSession.TouchAction.UP, 640, 360)
        await("updates") { phone.night.last() && phone.driving.last() == 0 && phone.touches.size == 2 }
        assertEquals(listOf(Triple(0, 640, 360), Triple(1, 640, 360)), phone.touches.toList())
    }

    @Test fun `a phone that ignores the cluster is reported`() {
        val (_, _) = start(phone(opensCluster = false))
        assertTrue(refused.await(12, TimeUnit.SECONDS))
        assertTrue(units.any { it.first == DisplayRole.MAIN })
    }

    @Test fun `no cluster offered means a plain session`() {
        val phone = phone()
        start(phone, config = ReceiverConfig(cluster = null))
        await("main") { units.isNotEmpty() }
        assertEquals(1, phone.offers.size)
    }

    @Test fun `a certificate from the wrong root is named as the reason`() {
        val (_, result) = start(phone(), pem = TestCertificates().headUnitPem(trusting = certificates.root))
        assertEquals(EndReason.IDENTITY_REJECTED, result.get(10, TimeUnit.SECONDS))
    }

    @Test fun `a phone whose certificate is not from the imported root is refused`() {
        val phone = phone()
        val (_, result) = start(phone, pem = certificates.headUnitPem(trusting = TestCertificates().root))
        assertEquals(EndReason.IDENTITY_REJECTED, result.get(10, TimeUnit.SECONDS))
        assertTrue("nothing was told to it", phone.offers.isEmpty())
    }

    @Test fun `a lost link and a goodbye are told apart, and a new session follows`() {
        val phone = phone()
        val (_, lost) = start(phone)
        await("picture") { units.isNotEmpty() }
        phone.dropLink()
        assertEquals(EndReason.LINK_LOST, lost.get(5, TimeUnit.SECONDS))
        units.clear()
        val (_, bye) = start(phone)
        await("picture after reconnecting") { units.isNotEmpty() }
        assertEquals(2, phone.connections.get())
        phone.sayBye()
        assertEquals(EndReason.PHONE_CLOSED, bye.get(5, TimeUnit.SECONDS))
    }

    @Test fun `identity files are read or refused with a reason`() {
        val good = certificates.headUnitPem()
        HeadUnitIdentity.fromPem(good)
        val rootless = runCatching { HeadUnitIdentity.fromPem(certificates.headUnitPem(trusting = null)) }.exceptionOrNull()
        assertEquals("no root certificate in the file", rootless?.message)
        val other = TestCertificates().headUnitPem()
        val mixed = good.substringBefore("-----BEGIN CERTIFICATE") + other.substring(other.indexOf("-----BEGIN CERTIFICATE"))
        for (bad in listOf("", good.substring(good.indexOf("-----BEGIN CERTIFICATE")), good.substringBefore("-----BEGIN CERTIFICATE"), mixed)) {
            assertNotNull(runCatching { HeadUnitIdentity.fromPem(bad) }.exceptionOrNull() as? IllegalArgumentException)
        }
    }

    private companion object { val shared by lazy { TestCertificates() } }
}
