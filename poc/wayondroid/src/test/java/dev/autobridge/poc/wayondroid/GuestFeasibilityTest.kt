package dev.autobridge.poc.wayondroid

import org.junit.Assert.assertEquals
import org.junit.Test

class GuestFeasibilityTest {
    private val clean = HostFacts(36, listOf("arm64-v8a"), 4096, 12_000, developerOptionsOn = false, adbOn = false, childLimitDisabled = false)
    private val survived = ProbeResult(started = 64, alive = 64, killedBySignal9 = 0, seconds = GuestFeasibility.MIN_SECONDS)
    private val trimmed = ProbeResult(started = 64, alive = 32, killedBySignal9 = 32, seconds = 20)

    private fun verdict(facts: HostFacts, probe: ProbeResult?) = GuestFeasibility.evaluate(facts, probe).verdict

    @Test fun `nothing is claimed before a probe`() = assertEquals(Verdict.NOT_PROVEN, verdict(clean, null))

    @Test fun `a full run on a clean phone clears only the process limit`() =
        assertEquals(Verdict.PROCESS_LIMIT_CLEARED, verdict(clean, survived))

    @Test fun `lost children block the guest`() = assertEquals(Verdict.BLOCKED, verdict(clean, trimmed))

    @Test fun `lost children block even with developer options on`() =
        assertEquals(Verdict.BLOCKED, verdict(clean.copy(developerOptionsOn = true), trimmed))

    @Test fun `every blocker is named, not only the first`() =
        assertEquals(2, GuestFeasibility.evaluate(clean.copy(pageSize = 16_384), trimmed).reasons.size)

    @Test fun `a pass with help from settings does not count`() {
        assertEquals(Verdict.INVALID_TEST, verdict(clean.copy(developerOptionsOn = true), survived))
        assertEquals(Verdict.INVALID_TEST, verdict(clean.copy(adbOn = true), survived))
        assertEquals(Verdict.INVALID_TEST, verdict(clean.copy(childLimitDisabled = true), survived))
    }

    @Test fun `an unreadable developer options state does not count as off`() =
        assertEquals(Verdict.INVALID_TEST, verdict(clean.copy(developerOptionsOn = null), survived))

    @Test fun `short or small runs prove nothing`() {
        assertEquals(Verdict.NOT_PROVEN, verdict(clean, survived.copy(seconds = GuestFeasibility.MIN_SECONDS - 1)))
        assertEquals(Verdict.NOT_PROVEN, verdict(clean, survived.copy(started = 20, alive = 20)))
    }

    @Test fun `16 KB pages and 32-bit phones are blocked outright`() {
        assertEquals(Verdict.BLOCKED, verdict(clean.copy(pageSize = 16_384), survived))
        assertEquals(Verdict.BLOCKED, verdict(clean.copy(abis = listOf("armeabi-v7a")), survived))
    }
}
