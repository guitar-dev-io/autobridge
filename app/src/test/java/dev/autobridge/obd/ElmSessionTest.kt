package dev.autobridge.obd

import dev.autobridge.obd.profile.BuiltInProfiles
import dev.autobridge.obd.profile.Formula
import dev.autobridge.obd.profile.ProfileCodec
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A scripted adapter: answers each command from a table, split into chunks like BLE does. */
private class FakeAdapter(
    private val answers: Map<String, String>,
    /** What an unknown command gets; null means the adapter stays silent. */
    private val otherwise: String? = "NO DATA\r>",
    private val split: Int = 4,
) : ObdTransport {
    override var onChunk: ((String) -> Unit)? = null
    override var onClosed: ((String?) -> Unit)? = null
    val sent = mutableListOf<String>()

    override suspend fun connect() {}

    override suspend fun write(text: String) {
        val command = text.trim()
        sent += command
        val answer = answers[command] ?: otherwise ?: return // silent: the request times out
        answer.chunked(split).forEach { onChunk?.invoke(it) }
    }

    override fun close() {}
}

@OptIn(ExperimentalCoroutinesApi::class)
class ElmSessionTest {
    @Test fun answerEndsAtThePrompt() = runTest {
        val adapter = FakeAdapter(mapOf("010C" to "41 0C 13 88 \r\r>"))
        val rpm = BuiltInProfiles.find(BuiltInProfiles.GENERIC_ID)!!.candidates("rpm").single()
        val reply = ElmSession(adapter).read(rpm)
        assertEquals(1250f, Formula.parse(rpm.formula)!!.evaluate((reply as Reply.Value).data)!!, 0.01f)
    }

    @Test fun aSilentAdapterTimesOut() = runTest {
        val session = ElmSession(FakeAdapter(emptyMap(), otherwise = null))
        var timedOut = false
        try { session.request("010C", 500) } catch (_: ObdTimeoutException) { timedOut = true }
        assertTrue(timedOut)
    }

    @Test fun pollerSetsUpTheAdapterAndPublishesValues() = runTest {
        val adapter = FakeAdapter(
            mapOf(
                "ATZ" to "ELM327 v2.2\r>", "ATE0" to "OK\r>", "ATL0" to "OK\r>", "ATS0" to "OK\r>",
                "ATH0" to "OK\r>", "ATAT1" to "OK\r>", "ATSP0" to "OK\r>",
                "0100" to "SEARCHING...\r41 00 BE 3E B8 11\r>", "ATDPN" to "A6\r>",
                "010C" to "41 0C 0B B8\r>", "010D" to "41 0D 3C\r>",
            )
        )
        val seen = mutableMapOf<Gauge, Float>()
        val poller = ObdPoller(ElmSession(adapter), BuiltInProfiles.findResolved("ford_ranger_pjpk")!!) { g, v -> seen[g] = v }
        poller.initialize()
        assertEquals("A6", poller.protocol)
        val job = launch { poller.poll() }
        // Let a couple of passes run, then stop it.
        testScheduler.advanceTimeBy(2_000)
        job.cancel()
        assertEquals(750f, seen[Gauge.RPM]!!, 0.01f)
        assertEquals(60f, seen[Gauge.SPEED]!!, 0f)
    }

    @Test fun anUnansweredCarFailsTheSetup() = runTest {
        val adapter = FakeAdapter(
            mapOf(
                "ATZ" to ">", "ATE0" to ">", "ATL0" to ">", "ATS0" to ">", "ATH0" to ">", "ATAT1" to ">",
                "ATSP0" to ">", "0100" to "UNABLE TO CONNECT\r>",
            )
        )
        var failure: ObdFailure? = null
        try { ObdPoller(ElmSession(adapter), BuiltInProfiles.findResolved("ford_ranger_pjpk")!!) { _, _ -> }.initialize() } catch (e: ObdFailure) { failure = e }
        assertTrue(failure != null)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ProfilePollerTest {
    private val setup = mapOf(
        "ATZ" to "ELM327 v2.2\r>", "ATE0" to "OK\r>", "ATL0" to "OK\r>", "ATS0" to "OK\r>",
        "ATH0" to "OK\r>", "ATAT1" to "OK\r>", "ATST64" to "OK\r>", "ATSP0" to "OK\r>",
        "0100" to "41 00 BE 3E B8 11\r>", "ATDPN" to "A6\r>",
    )

    @Test fun aGaugeOnlyAProfileDefinesIsReadWithItsOwnFormulaAndHeader() = runTest {
        val profile = ProfileCodec.decode(
            """
            id: my_truck
            name: My truck
            pid: rpm | RPM | 010C | 2 | - | (A*256+B)/4 | rpm | 0..5000 | - | -
            pid: oil | Oil temperature | 221234 | 2 | 7E0 | (A*256+B)/10-40 | °C | 0..150 | -40..200 | -
            """.trimIndent()
        ).profile!!
        val adapter = FakeAdapter(setup + mapOf("010C" to "41 0C 0B B8\r>", "221234" to "62 12 34 03 E8\r>"))
        val seen = mutableMapOf<Gauge, Float>()
        val poller = ObdPoller(ElmSession(adapter), profile) { g, v -> seen[g] = v }
        poller.initialize()
        val job = launch { poller.poll() }
        testScheduler.advanceTimeBy(2_000)
        job.cancel()
        assertEquals(750f, seen[Gauge.RPM]!!, 0.01f)
        // 0x03E8 = 1000; 1000/10-40 = 60.
        assertEquals(60f, seen[Gauge("oil")]!!, 0.01f)
        assertTrue("the oil request went to the engine module", adapter.sent.contains("ATSH7E0"))
    }

    @Test fun aGaugeWithTwoCandidatesFallsBackWhenTheFirstIsRefused() = runTest {
        val profile = ProfileCodec.decode(
            """
            id: my_truck
            name: My truck
            pid: rpm | RPM | 010C | 2 | - | (A*256+B)/4 | rpm | 0..5000 | - | -
            pid: atf | Gearbox oil | 221674 | 2 | 7E1 | A | °C | 0..150 | - | -
            pid: atf | Gearbox oil | 221E1C | 2 | 7E1 | (A*256+B)/16 | °C | 0..150 | - | -
            """.trimIndent()
        ).profile!!
        // The first candidate is refused (7F 22 31), the second answers.
        val adapter = FakeAdapter(
            setup + mapOf("010C" to "41 0C 0B B8\r>", "221674" to "7F 22 31\r>", "221E1C" to "62 1E 1C 05 A0\r>")
        )
        val seen = mutableMapOf<Gauge, Float>()
        val poller = ObdPoller(ElmSession(adapter), profile) { g, v -> seen[g] = v }
        poller.initialize()
        val job = launch { poller.poll() }
        testScheduler.advanceTimeBy(5_000)
        job.cancel()
        assertEquals(90f, seen[Gauge.ATF]!!, 0.01f)
    }

    @Test fun theLastWorkingProtocolIsTriedFirstAndSkipsTheSearch() = runTest {
        val adapter = FakeAdapter(setup + mapOf("ATSP6" to "OK\r>", "ATDPN" to "6\r>"))
        val poller = ObdPoller(ElmSession(adapter), BuiltInProfiles.findResolved("generic_obd2")!!) { _, _ -> }
        poller.initialize('6')
        assertTrue(adapter.sent.any { it.trim() == "ATSP6" })
        assertTrue("no automatic search", adapter.sent.none { it.trim() == "ATSP0" })
        assertEquals('6', poller.protocolDigit)
    }

    @Test fun aCarThatIgnoresTheRememberedProtocolFallsBackToTheSearch() = runTest {
        // Answers 0100 only after ATSP0, like a car whose protocol changed.
        val sent = mutableListOf<String>()
        var auto = false
        val adapter = object : ObdTransport {
            override var onChunk: ((String) -> Unit)? = null
            override var onClosed: ((String?) -> Unit)? = null
            override suspend fun connect() {}
            override suspend fun write(text: String) {
                val c = text.trim(); sent += c
                if (c == "ATSP0") auto = true
                val answer = when (c) {
                    "0100" -> if (auto) "41 00 BE 3E B8 11\r>" else "UNABLE TO CONNECT\r>"
                    "ATDPN" -> "A6\r>"
                    else -> "OK\r>"
                }
                onChunk?.invoke(answer)
            }
            override fun close() {}
        }
        val poller = ObdPoller(ElmSession(adapter), BuiltInProfiles.findResolved("generic_obd2")!!) { _, _ -> }
        poller.initialize('7')
        assertTrue(sent.indexOf("ATSP7") in 0 until sent.indexOf("ATSP0"))
        assertEquals('6', poller.protocolDigit)
    }

    private val threeGauges = ProfileCodec.decode(
        """
        id: my_car
        name: My car
        pid: rpm | RPM | 010C | 2 | - | (A*256+B)/4 | rpm | 0..5000 | - | -
        pid: battery | Battery | 0142 | 2 | - | (A*256+B)/1000 | V | 10..16 | - | -
        pid: battery | Battery | 221172 | 1 | 7E0 | A/16 | V | 10..16 | - | -
        pid: oil_temp | Oil | 015C | 1 | - | A-40 | °C | 0..150 | - | -
        """.trimIndent()
    ).profile!!

    // 0140 lists 41 only, so 42 and 5C are missing from the car's own list.
    private val support = setup + mapOf(
        "0120" to "41 20 00 00 00 01\r>", "0140" to "41 40 80 00 00 00\r>",
        "010C" to "41 0C 0B B8\r>", "221172" to "62 11 72 DC\r>",
    )

    @Test fun aReadingTheCarDoesNotListIsTriedOnceAndAListedOneGoesFirst() = runTest {
        val adapter = FakeAdapter(support)
        val seen = mutableMapOf<Gauge, Float>()
        val poller = ObdPoller(ElmSession(adapter), threeGauges) { g, v -> seen[g] = v }
        poller.initialize()
        assertEquals(setOf("oil_temp"), poller.unlistedGauges)
        val job = launch { poller.poll() }
        testScheduler.advanceTimeBy(60_000)
        job.cancel()
        assertEquals(1, adapter.sent.count { it == "015C" })
        assertEquals("the maker's own PID answers, so the unlisted one is never needed", 0, adapter.sent.count { it == "0142" })
        assertEquals(13.75f, seen[Gauge.BATTERY]!!, 0.01f)
    }

    @Test fun aSlowGaugeNobodyShowsIsNotAskedFor() = runTest {
        val adapter = FakeAdapter(support)
        var shown = false
        val poller = ObdPoller(ElmSession(adapter), threeGauges, wanted = { it != "battery" || shown }) { _, _ -> }
        poller.initialize()
        val job = launch { poller.poll() }
        testScheduler.advanceTimeBy(5_000)
        assertEquals(0, adapter.sent.count { it == "221172" })
        shown = true
        testScheduler.advanceTimeBy(5_000)
        job.cancel()
        assertTrue(adapter.sent.count { it == "221172" } > 1)
    }
}
