package dev.autobridge.duoscreen.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DuoScreenRelayRetryTest {
    private val retry = DuoScreenRelayRetry()

    @Test
    fun anAppThatNeverAnswersIsTriedLessOftenAndThenGivenUp() {
        val tries = mutableListOf<Long>()
        var now = 0L
        while (true) {
            if (retry.shouldTry(100, now)) {
                tries += now
                if (retry.onFailed(now)) break
            }
            now += 1_000L
        }
        assertEquals(
            listOf(2L, 4L, 8L, 16L, 32L, 60L, 60L, 60L, 60L, 60L),
            tries.zipWithNext { a, b -> (b - a) / 1_000L },
        )
    }

    @Test
    fun aNewProcessOfTheAppIsTriedAtOnceAndCountsAfresh() {
        repeat(DuoScreenRelayRetry.MAX_FAILURES - 1) {
            retry.shouldTry(100, 0L)
            assertFalse(retry.onFailed(0L))
        }
        assertFalse(retry.shouldTry(100, 1_000L))
        assertTrue(retry.shouldTry(200, 1_000L))
        assertFalse(retry.onFailed(1_000L))
        assertTrue(retry.shouldTry(200, 3_000L))
    }

    @Test
    fun reachingTheAppClearsEarlierFailures() {
        retry.shouldTry(100, 0L)
        repeat(DuoScreenRelayRetry.MAX_FAILURES - 1) { retry.onFailed(0L) }
        retry.onReached()
        assertTrue(retry.shouldTry(100, 0L))
        assertFalse(retry.onFailed(0L))
    }
}
