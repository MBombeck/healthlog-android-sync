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

/** When a server that gives no answer turns into a notification, over the stored state and in the order a run writes it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConnectionNoticeTest {
    private val state = AppState(RuntimeEnvironment.getApplication())
    private val hour = 3_600_000L
    private lateinit var pairing: String

    @Before
    fun pair() {
        pairing = runBlocking { state.savePairing("https://healthlog.example.org/", "sealed") }
    }

    /** A run that ends with [code] at [hours]; true when it notifies. */
    private suspend fun fails(code: String, hours: Int): Boolean = state.recordError(code, pairing, now = hours * hour)

    @Test
    fun `an unreachable server is said after a day without an answer, once`() = runBlocking {
        for (h in 1..24) assertFalse("hour $h", fails(SyncError.SERVER_UNREACHABLE, h))
        assertTrue(fails(SyncError.SERVER_UNREACHABLE, 25))
        // A phone without a network learns nothing new about the server.
        assertFalse(fails(SyncError.OFFLINE, 26))
        // Nor does a run that stopped at Health Connect, before it asked the server.
        assertFalse(fails(SyncError.HEALTH_CONNECT_BUSY, 26))
        assertFalse(fails(SyncError.SERVER_UNREACHABLE, 27))
        state.recordSuccess(at = 28 * hour, sent = 1, backfillPending = false)
        assertFalse(fails(SyncError.SERVER_UNREACHABLE, 29))
        assertFalse(fails(SyncError.HEALTH_CONNECT_BUSY, 40))
        assertTrue(fails(SyncError.SERVER_UNREACHABLE, 53))
    }

    @Test
    fun `a server that answers and then breaks off every upload is not said to be silent`() = runBlocking {
        for (h in 1..72) {
            state.recordAnswer()
            state.clearError()
            assertFalse("hour $h", fails(SyncError.SERVER_UNREACHABLE, h))
        }
    }

    @Test
    fun `a phone that was off for days says nothing at the first failed call`() = runBlocking {
        state.recordSuccess(at = 0, sent = 1, backfillPending = false)
        assertFalse(fails(SyncError.SERVER_UNREACHABLE, 72))
    }

    @Test
    fun `any answer ends the silence, a refusal too`() = runBlocking {
        for (answer in listOf(SyncError.SERVER, SyncError.SERVER_REFUSED)) {
            fails(SyncError.SERVER_UNREACHABLE, 1)
            assertFalse(fails(answer, 20))
            assertFalse(answer, fails(SyncError.SERVER_UNREACHABLE, 26))
            state.recordAnswer()
            assertNull(state.lastError())
        }
    }

    @Test
    fun `a certificate is said when it lasts an hour, not at a retry a minute later`() = runBlocking {
        assertFalse(state.recordError(SyncError.CERTIFICATE, pairing, now = 0))
        assertFalse(state.recordError(SyncError.CERTIFICATE, pairing, now = 60_000))
        assertTrue(state.recordError(SyncError.CERTIFICATE, pairing, now = hour))
        assertFalse(state.recordError(SyncError.CERTIFICATE, pairing, now = 2 * hour))
    }

    @Test
    fun `a server that is off at night and has a bad certificate by day is said once`() = runBlocking {
        val said = (1..24 * 7).filter { h -> fails(if (h % 24 in 8..20) SyncError.CERTIFICATE else SyncError.SERVER_UNREACHABLE, h) }
        assertEquals("$said", 1, said.size)
        // It answered in between: silence from here on is a new one.
        state.recordAnswer()
        assertFalse(fails(SyncError.CERTIFICATE, 200))
        assertTrue(fails(SyncError.CERTIFICATE, 201))
    }

    @Test
    fun `two missing permissions that take turns are said once each`() = runBlocking {
        // With everything withdrawn the open app meets the one and the hourly run the other.
        val said = (1..20).flatMap { h -> listOf(SyncError.NO_BACKGROUND, SyncError.NO_PERMISSION).filter { fails(it, h) } }
        assertEquals(listOf(SyncError.NO_BACKGROUND, SyncError.NO_PERMISSION), said)
    }

    @Test
    fun `a run that never got to the server does not end its silence`() = runBlocking {
        fails(SyncError.SERVER_UNREACHABLE, 1)
        fails(SyncError.NO_BACKGROUND, 12)
        fails(SyncError.HEALTH_CONNECT_OUTDATED, 13)
        assertTrue(fails(SyncError.SERVER_UNREACHABLE, 26))
    }

    @Test
    fun `an answer settles what was on the way to the server and nothing else`() = runBlocking {
        fails(SyncError.OFFLINE, 1)
        state.recordAnswer()
        assertNull(state.lastError())
        assertTrue(fails(SyncError.NO_PERMISSION, 2))
        state.recordAnswer()
        assertEquals(SyncError.NO_PERMISSION, state.lastError())
        assertFalse(fails(SyncError.NO_PERMISSION, 3))
    }

    @Test
    fun `a new pairing keeps the settings, drops the old outcome, and an old run says nothing about it`() = runBlocking {
        state.setWifiOnly(true)
        state.setScreenTimeApps(true)
        state.recordImportTypes(pairing, setOf("WeightRecord"))
        state.putOff("MAKER")
        state.recordSuccess(at = hour, sent = 5, backfillPending = false, dropped = 2)
        fails(SyncError.SERVER, 2)
        val old = pairing
        pairing = state.savePairing("https://new.example.org/", "sealed too")

        assertFalse(state.recordError(SyncError.UNAUTHORIZED, old, now = 3 * hour))
        val s = state.status.first()
        assertEquals("https://new.example.org/", s.server)
        assertNull(s.lastError)
        assertNull(s.lastSuccessAt)
        assertEquals(0, s.lastDropped)
        assertTrue(s.runs.isEmpty())
        assertTrue(s.backfillPending)
        assertTrue(s.wifiOnly)
        // App names were allowed to go to the old server.
        assertFalse(s.screenTimeApps)
        assertFalse(s.healthRead)
        assertTrue("MAKER" in s.putOff)
        state.setWifiOnly(false)
    }
}
