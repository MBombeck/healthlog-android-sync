package dev.healthlog.sync

import dev.healthlog.sync.api.ApiException
import dev.healthlog.sync.sync.Pacer
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** How a run spaces its requests, on a clock that moves only when somebody waits. */
class PacerTest {
    private var now = 1_000_000L
    private fun pacer(perMinute: Int = 60) = Pacer(perMinute, { now }) { now += it }

    /** The server's own count: a minute from when the first request arrives, then the next. */
    private inner class Minute(private val limit: Int) {
        private var from = 0L
        private var count = 0
        var refused = 0
        fun arrives(delay: Long) {
            val at = now + delay
            if (at - from >= 60_000) {
                from = at
                count = 0
            }
            if (++count > limit) refused++
        }
    }

    @Test
    fun `a first request that is slow to arrive does not push a later one over the server's limit`() = runTest {
        val server = Minute(limit = 60)
        val pacer = pacer()
        repeat(200) { i -> pacer.send { server.arrives(delay = if (i % 50 == 0) 800 else 20) } }
        assertEquals(0, server.refused)
    }

    @Test
    fun `a clock set back by an hour does not hold the run up for an hour`() = runTest {
        var slept = 0L
        val pacer = Pacer(60, { now }) { slept += it }
        pacer.send { }
        now -= 3_600_000
        pacer.send { }
        assertTrue("$slept", slept <= 2_000)
    }

    @Test
    fun `a short wait the server asks for is waited out, with the same request`() = runTest {
        var tries = 0
        val start = now
        val answer = pacer().send {
            if (++tries == 1) throw ApiException.RetryLater(429, 5)
            "taken"
        }
        assertEquals("taken", answer)
        assertEquals(2, tries)
        assertTrue(now - start >= 5_000)
    }

    @Test
    fun `a long wait, one without a time, and one after the other without end are for the next run`() = runTest {
        for (answer in listOf(ApiException.RetryLater(503, 600), ApiException.RetryLater(502, null))) {
            var tries = 0
            assertEquals(answer, runCatching { pacer().send<Unit> { tries++; throw answer } }.exceptionOrNull())
            assertEquals(1, tries)
        }
        val start = now
        assertTrue(runCatching { pacer().send<Unit> { throw ApiException.RetryLater(429, 20) } }.isFailure)
        assertTrue(now - start <= Pacer.MOST_WAITING_MS + 10_000)
    }
}
