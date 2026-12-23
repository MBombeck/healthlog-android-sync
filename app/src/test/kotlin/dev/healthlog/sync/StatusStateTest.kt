package dev.healthlog.sync

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** What the status screen reads while a run is going, not only after it ended. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StatusStateTest {
    private val state = AppState(RuntimeEnvironment.getApplication())

    @Test
    fun `an error from an earlier run goes when a run gets past its checks, and can notify again later`() = runBlocking {
        state.recordError(SyncError.NO_PERMISSION)
        assertTrue(state.claimNotification(SyncError.NO_PERMISSION))
        assertFalse(state.claimNotification(SyncError.NO_PERMISSION))
        assertEquals(SyncError.NO_PERMISSION, state.status.first().lastError)

        state.clearError()

        assertNull(state.status.first().lastError)
        assertNull(state.lastError())
        // Nothing else of the status moved: no run has succeeded yet.
        assertNull(state.status.first().lastSuccessAt)
        // The same problem coming back later is a new problem.
        assertTrue(state.claimNotification(SyncError.NO_PERMISSION))
    }

    @Test
    fun `a server that answers and then breaks off every upload is not said once per run`() = runBlocking {
        val hour = 3_600_000L
        state.recordSuccess(at = 0, sent = 1, backfillPending = false)
        for (run in 1..72) {
            // The server answers what the run asks first; the upload then fails.
            state.clearError()
            assertFalse("hour $run", state.claimNotification(SyncError.SERVER_UNREACHABLE, now = run * hour))
            state.recordError(SyncError.SERVER_UNREACHABLE)
        }
    }

    @Test
    fun `a phone that was off for days says nothing at the first failed call`() = runBlocking {
        state.recordSuccess(at = 0, sent = 1, backfillPending = false)
        assertFalse(state.claimNotification(SyncError.SERVER_UNREACHABLE, now = 72 * 3_600_000L))
    }

    @Test
    fun `a background hint stays put off`() = runBlocking {
        state.putOff("MAKER")
        state.putOff("UNUSED")
        assertEquals(setOf("MAKER", "UNUSED"), state.status.first().putOff)
    }

    @Test
    fun `first-import progress is there before the first run has ended`() = runBlocking {
        state.recordBackfillProgress(done = 3, total = 26)
        val during = state.status.first()
        assertEquals(3, during.backfillDone)
        assertEquals(26, during.backfillTotal)
        assertTrue(during.backfillPending)
        assertNull(during.lastSuccessAt)

        state.recordSuccess(at = 1_000, sent = 10, backfillPending = false, backfillDone = 26, backfillTotal = 26)
        val after = state.status.first()
        assertEquals(26, after.backfillDone)
        assertFalse(after.backfillPending)
    }
}
