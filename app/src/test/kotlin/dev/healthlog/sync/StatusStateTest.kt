package dev.healthlog.sync

import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.health.DataGroup
import dev.healthlog.sync.health.RecordKinds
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
    fun `a new connection has to be agreed to, and one in use from before the app asked goes on`() = runBlocking {
        assertFalse(state.status.first().agreed)
        // Screen time that went out is no yes to health data.
        state.recordSuccess(at = 1_000, sent = 1, backfillPending = false)
        assertFalse(state.status.first().agreed)

        state.agree(offered = setOf(DataGroup.BODY), on = setOf(DataGroup.BODY))
        assertTrue(state.status.first().agreed)
        state.savePairing("https://new.example.org/", "sealed too")
        assertFalse(state.status.first().agreed)

        // As an update finds it: health data was read, and nothing about agreeing is stored.
        state.recordImportTypes(setOf("WeightRecord"))
        assertTrue(state.status.first().agreed)
        assertEquals(setOf(DataGroup.CYCLE), state.status.first().groupsOff)
    }

    @Test
    fun `a group keeps its switch while the server does not offer it`() = runBlocking {
        state.agree(offered = setOf(DataGroup.BODY, DataGroup.CYCLE), on = setOf(DataGroup.BODY))
        assertEquals(setOf(DataGroup.CYCLE), state.status.first().groupsOff)
        state.agree(offered = setOf(DataGroup.BODY, DataGroup.SLEEP), on = setOf(DataGroup.SLEEP))
        assertEquals(setOf(DataGroup.BODY, DataGroup.CYCLE), state.status.first().groupsOff)
        state.agree(offered = setOf(DataGroup.BODY, DataGroup.CYCLE), on = setOf(DataGroup.BODY, DataGroup.CYCLE))
        assertTrue(state.status.first().groupsOff.isEmpty())
    }

    @Test
    fun `the cycle stays off for a connection until the user has switched it on there`() = runBlocking {
        val everything = RecordKinds.permissions(RecordKinds.all)
        val offer = StateResponse(wantedTypes = listOf("WeightRecord", "MenstruationFlowRecord", "SexualActivityRecord"))
        suspend fun read() = state.status.first().let { s -> RecordKinds.select(everything, offer) { it.group !in s.groupsOff }.kinds.map { it.name } }

        // Not offered when the user chose; the server lists it later, and the last connection left the permissions.
        state.agree(offered = setOf(DataGroup.BODY), on = setOf(DataGroup.BODY))
        assertEquals(listOf("WeightRecord"), read())
        val offered = RecordKinds.chosen(RecordKinds.useful(offer), emptySet())
        assertEquals(setOf(DataGroup.BODY), RecordKinds.preset(offered, state.status.first().groupsOff, everything))

        val both = setOf(DataGroup.BODY, DataGroup.CYCLE)
        state.agree(offered = both, on = both)
        assertEquals(3, read().size)
        // Not offered for a while, it keeps what was chosen; a new connection asks again.
        state.agree(offered = setOf(DataGroup.BODY), on = setOf(DataGroup.BODY))
        assertEquals(3, read().size)
        state.savePairing("https://new.example.org/", "sealed too")
        assertEquals(listOf("WeightRecord"), read())
    }

    @Test
    fun `screen time that goes out before the user chose leaves the first import to come`() = runBlocking {
        state.recordSuccess(at = 1_000, sent = 1, backfillPending = false)
        // Nothing is being imported yet, and the screen does not say so.
        assertFalse(state.status.first().backfillPending)
        state.agree(offered = setOf(DataGroup.BODY), on = setOf(DataGroup.BODY))
        state.recordImportTypes(setOf("WeightRecord"))
        assertTrue(state.status.first().backfillPending)
    }

    @Test
    fun `what the server takes is kept for the screens, and an answer without any type changes nothing`() = runBlocking {
        assertNull(state.status.first().usefulTypes)
        state.recordOffer(StateResponse(wantedTypes = listOf("WeightRecord", "SomethingNewRecord"), wantedAggregates = listOf(WireAggregate.STEPS)))
        assertEquals(setOf("StepsRecord", "WeightRecord"), state.status.first().usefulTypes)
        state.recordOffer(StateResponse())
        assertEquals(setOf("StepsRecord", "WeightRecord"), state.status.first().usefulTypes)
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
