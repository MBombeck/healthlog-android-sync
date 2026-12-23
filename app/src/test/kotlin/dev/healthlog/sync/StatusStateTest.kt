package dev.healthlog.sync

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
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

    /** The store outlives a test; a new pairing starts it over. */
    @Before
    fun pair() {
        runBlocking { state.savePairing("https://healthlog.example.org/", "sealed") }
    }

    @Test
    fun `an error from an earlier run goes when a run gets past its checks, and can notify again later`() = runBlocking {
        val pairing = state.pairingId()
        assertTrue(state.recordError(SyncError.NO_PERMISSION, pairing))
        assertFalse(state.recordError(SyncError.NO_PERMISSION, pairing))
        assertEquals(SyncError.NO_PERMISSION, state.status.first().lastError)

        state.clearError()

        assertNull(state.status.first().lastError)
        assertNull(state.lastError())
        // Nothing else of the status moved: no run has succeeded yet.
        assertNull(state.status.first().lastSuccessAt)
        // The same problem coming back later is a new problem.
        assertTrue(state.recordError(SyncError.NO_PERMISSION, pairing))
    }

    @Test
    fun `the app asks for notifications once, and once more after the permission was there and went`() = runBlocking {
        state.notificationsAllowed()
        assertTrue(state.firstNotificationAsk())
        assertFalse(state.firstNotificationAsk())
        state.notificationsAllowed()
        assertTrue(state.firstNotificationAsk())
        assertFalse(state.firstNotificationAsk())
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
