package dev.autobridge.poc.wayondroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class ChildProcessProbeTest {
    @Test fun `counts living children and leaves none behind`() {
        val probe = ChildProcessProbe(5, listOf("sleep", "61.0371"))
        try {
            probe.start()
            assertEquals(ProbeResult(5, 5, 0, 1), probe.census(1))
            assertEquals(5, markedSleepers())
        } finally {
            probe.stop()
        }
        val deadline = System.nanoTime() + 5_000_000_000
        while (markedSleepers() > 0 && System.nanoTime() < deadline) Thread.sleep(20)
        assertEquals(0, markedSleepers())
        assertEquals(0, probe.census(2).started)
    }

    /** Asks the system rather than the probe, by an argument no other sleep would have. */
    private fun markedSleepers(): Int =
        ProcessBuilder("pgrep", "-f", "^sleep 61.0371").start().inputStream.bufferedReader().readLines().size

    @Test fun `a child ended by signal 9 is counted as such`() {
        val probe = ChildProcessProbe(1, listOf("sh", "-c", "kill -9 $$"))
        try {
            probe.start()
            val deadline = System.nanoTime() + 5_000_000_000
            while (probe.census(0).alive > 0 && System.nanoTime() < deadline) Thread.sleep(20)
            assertEquals(ProbeResult(1, 0, 1, 0), probe.census(0))
        } finally {
            probe.stop()
        }
    }

    @Test fun `a child that cannot start is an error, not a result`() {
        assertThrows(IOException::class.java) { ChildProcessProbe(3, listOf("/no/such/program")).start() }
    }
}
