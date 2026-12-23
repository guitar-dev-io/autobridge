package dev.autobridge.obd

import dev.autobridge.obd.profile.BuiltInProfiles
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DemoTransportTest {
    @Test fun everyProfileFillsItsMainGaugesWithSensibleValues() {
        for (profile in BuiltInProfiles.all) runTest {
            val seen = HashMap<Gauge, MutableList<Float>>()
            val poller = ObdPoller(ElmSession(DemoTransport { testScheduler.currentTime }), profile) { g, v ->
                seen.getOrPut(g) { ArrayList() } += v
            }
            poller.initialize()
            assertTrue(poller.isCan)
            val job = launch { poller.poll() }
            testScheduler.advanceTimeBy(180_000)
            job.cancel()
            val expected = listOf(Gauge.RPM, Gauge.SPEED, Gauge.COOLANT, Gauge.MAP, Gauge.BARO, Gauge.BATTERY, Gauge.FUEL_LEVEL, Gauge.OIL_TEMP, Gauge.FUEL_RATE) +
                if (profile.knownMake == "Ford") listOf(Gauge.ATF) else emptyList()
            for (gauge in expected) {
                val pid = profile.candidates(gauge.id).first()
                val values = checkNotNull(seen[gauge]) { "${profile.id} $gauge" }
                assertTrue("${profile.id} $gauge ${values.min()}..${values.max()}", values.all { it in pid.min..pid.max })
            }
            assertTrue("it drives and stops", seen[Gauge.SPEED]!!.min() < 5f && seen[Gauge.SPEED]!!.max() > 90f)
        }
    }

    @Test fun itsCodesClearExceptThePermanentOne() {
        val car = DemoTransport { 0L }
        assertEquals(listOf("P0301", "P0420"), DtcParser.parse(car.answer("03"), 0x43, true))
        assertEquals(true, DtcParser.checkEngineLight(car.answer("0101")))
        assertEquals(listOf("P0171"), DtcParser.parse(car.answer("07"), 0x47, true))
        assertEquals("44", car.answer("04"))
        assertEquals(false, DtcParser.checkEngineLight(car.answer("0101")))
        assertTrue(DtcParser.answered(car.answer("03"), 0x43))
        assertTrue(DtcParser.parse(car.answer("03"), 0x43, true).isEmpty())
        assertEquals(listOf("P0420"), DtcParser.parse(car.answer("0A"), 0x4A, true))
    }
}
