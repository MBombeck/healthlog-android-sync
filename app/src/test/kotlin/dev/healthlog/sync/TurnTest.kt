package dev.healthlog.sync

import dev.healthlog.sync.sync.Turn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TurnTest {
    private val turn = Turn()
    private var again = 0

    private suspend fun take(ask: Boolean, work: suspend () -> String): String? = turn.take(ask, { again++ }, work)

    @Test
    fun `the hourly run ends at once while a first import is at work, and nothing is made up for`() = runTest {
        val done = CompletableDeferred<String>()
        val import = launch { assertEquals("import", take(ask = true) { done.await() }) }
        runCurrent()
        assertNull(take(ask = false) { "hourly" })
        done.complete("import")
        import.join()
        assertEquals(0, again)
        assertEquals("next hour", take(ask = false) { "next hour" })
    }

    @Test
    fun `what the user asked for meanwhile comes once, after the run at work`() = runTest {
        val done = CompletableDeferred<String>()
        val import = launch { take(ask = false) { done.await() } }
        runCurrent()
        repeat(3) { assertNull(take(ask = true) { "changed" }) }
        assertEquals(0, again)
        done.complete("import")
        import.join()
        assertEquals(1, again)
    }

    @Test
    fun `it comes too when the run at work is cancelled, as pairing again does`() = runTest {
        val old = launch { take(ask = true) { awaitCancellation() } }
        runCurrent()
        assertNull(take(ask = true) { "new pairing" })
        old.cancelAndJoin()
        assertEquals(1, again)
    }

    @Test
    fun `stopping ends the work, not the one who runs it`() = runTest {
        var stopped = false
        val run = launch {
            try {
                take(ask = false) { awaitCancellation() }
            } catch (e: CancellationException) {
                // Where the worker asks whether it was cancelled itself.
                assertTrue(coroutineContext[Job]!!.isActive)
                stopped = true
            }
        }
        runCurrent()
        turn.stop()
        run.join()
        assertTrue(stopped)
        assertEquals("free again", take(ask = false) { "free again" })
        // Nothing at work, nothing to stop.
        turn.stop()
    }

    /** Opening the app during an hourly run asks for one more; pausing takes that back. */
    @Test
    fun `stopping also drops what was asked for meanwhile`() = runTest {
        val run = launch {
            try {
                take(ask = false) { awaitCancellation() }
            } catch (e: CancellationException) {
                assertTrue(coroutineContext[Job]!!.isActive)
            }
        }
        runCurrent()
        assertNull(take(ask = true) { "the app was opened" })
        turn.stop()
        run.join()
        assertEquals(0, again)
    }
}
